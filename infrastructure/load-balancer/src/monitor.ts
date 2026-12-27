import {
  CloudFrontKeyValueStoreClient,
  DescribeKeyValueStoreCommand,
  GetKeyCommand,
  PutKeyCommand,
} from "@aws-sdk/client-cloudfront-keyvaluestore";
import {
  CloudWatchClient,
  DescribeAlarmsCommand,
  PutMetricDataCommand,
} from "@aws-sdk/client-cloudwatch";
import {
  DynamoDBClient,
  GetItemCommand,
  PutItemCommand,
} from "@aws-sdk/client-dynamodb";
import { advanceCircuit, type RouteMode } from "./circuit-state.js";

const probeTimeoutMs = 5000;
const latencyThresholdMs = 2000;

const alarmName = requiredEnvironmentVariable("ALARM_NAME");
const kvsArn = requiredEnvironmentVariable("KVS_ARN");
const metricDimensionName = requiredEnvironmentVariable("METRIC_DIMENSION_NAME");
const metricDimensionValue = requiredEnvironmentVariable("METRIC_DIMENSION_VALUE");
const metricName = requiredEnvironmentVariable("METRIC_NAME");
const metricNamespace = requiredEnvironmentVariable("METRIC_NAMESPACE");
const primaryOriginUrl = requiredEnvironmentVariable("PRIMARY_ORIGIN_URL");
const routeModeKey = requiredEnvironmentVariable("ROUTE_MODE_KEY");
const stateTableName = requiredEnvironmentVariable("STATE_TABLE_NAME");

const cloudFrontKvs = new CloudFrontKeyValueStoreClient({
  region: process.env.AWS_REGION,
});
const cloudWatch = new CloudWatchClient({});
const dynamoDb = new DynamoDBClient({});

export async function handler(): Promise<void> {
  const latencyMs = await measurePrimaryLatency();

  await cloudWatch.send(new PutMetricDataCommand({
    Namespace: metricNamespace,
    MetricData: [{
      MetricName: metricName,
      Dimensions: [{ Name: metricDimensionName, Value: metricDimensionValue }],
      Timestamp: new Date(),
      Unit: "Milliseconds",
      Value: latencyMs,
    }],
  }));

  const alarmResult = await cloudWatch.send(new DescribeAlarmsCommand({
    AlarmNames: [alarmName],
  }));
  const alarmState = alarmResult.MetricAlarms?.[0]?.StateValue;
  if (!alarmState) {
    throw new Error(`CloudWatch alarm ${alarmName} was not found`);
  }

  const now = Date.now();
  const savedState = await dynamoDb.send(new GetItemCommand({
    TableName: stateTableName,
    Key: { id: { S: "circuit" } },
    ConsistentRead: true,
  }));

  const savedMode = savedState.Item?.mode?.S;
  const currentMode = savedMode ? parseRouteMode(savedMode) : "primary";
  const savedChangedAt = savedState.Item?.changedAt?.N;
  const changedAt = savedChangedAt ? Number(savedChangedAt) : now;
  if (!Number.isFinite(changedAt)) {
    throw new Error("Circuit-breaker state has an invalid changedAt timestamp");
  }

  const next = advanceCircuit({ mode: currentMode, changedAt }, alarmState, now);

  if (!savedState.Item || next.mode !== currentMode || next.changedAt !== changedAt) {
    await dynamoDb.send(new PutItemCommand({
      TableName: stateTableName,
      Item: {
        id: { S: "circuit" },
        mode: { S: next.mode },
        changedAt: { N: String(next.changedAt) },
      },
    }));
  }

  await syncRouteMode(next.mode);
  console.info(`Primary probe: ${latencyMs}ms; alarm: ${alarmState}; route mode: ${next.mode}`);
}

async function measurePrimaryLatency(): Promise<number> {
  const startedAt = Date.now();
  try {
    const response = await fetch(primaryOriginUrl, {
      method: "GET",
      redirect: "follow",
      signal: AbortSignal.timeout(probeTimeoutMs),
      headers: { "User-Agent": "tijdloze-load-balancer-health-probe" },
    });
    const latencyMs = Date.now() - startedAt;
    await response.body?.cancel();

    if (response.status >= 500) {
      console.error(`Primary health probe returned HTTP ${response.status}`);
      return Math.max(latencyMs, latencyThresholdMs + 1);
    }

    return Math.max(latencyMs, 1);
  } catch (error) {
    console.error("Primary health probe failed", error);
    return probeTimeoutMs;
  }
}

async function syncRouteMode(mode: RouteMode): Promise<void> {
  const description = await cloudFrontKvs.send(new DescribeKeyValueStoreCommand({
    KvsARN: kvsArn,
  }));
  if (description.Status !== "READY" || !description.ETag) {
    throw new Error(`CloudFront KeyValueStore is not ready (status: ${description.Status ?? "unknown"})`);
  }

  let currentValue: string | undefined;
  try {
    const currentKey = await cloudFrontKvs.send(new GetKeyCommand({
      KvsARN: kvsArn,
      Key: routeModeKey,
    }));
    currentValue = currentKey.Value;
  } catch (error) {
    if (!(error instanceof Error) || error.name !== "ResourceNotFoundException") {
      throw error;
    }
  }

  if (currentValue === mode) {
    return;
  }

  await cloudFrontKvs.send(new PutKeyCommand({
    KvsARN: kvsArn,
    Key: routeModeKey,
    Value: mode,
    IfMatch: description.ETag,
  }));
}

function parseRouteMode(value: string): RouteMode {
  if (value === "primary" || value === "fallback" || value === "canary") {
    return value;
  }
  throw new Error(`Unknown circuit-breaker route mode: ${value}`);
}

function requiredEnvironmentVariable(name: string): string {
  const value = process.env[name];
  if (!value) {
    throw new Error(`Missing required environment variable: ${name}`);
  }
  return value;
}
