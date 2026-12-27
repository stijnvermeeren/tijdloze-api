import { readFileSync } from "node:fs";
import * as aws from "@pulumi/aws";
import * as pulumi from "@pulumi/pulumi";

const config = new pulumi.Config();
const primaryOriginDomain = config.require("primaryOriginDomain");
const fallbackOriginDomain = config.require("fallbackOriginDomain");
const primaryHealthCheckPath = config.get("primaryHealthCheckPath") ?? "/";

const primaryOriginId = "tijdlozeRocks";
const fallbackOriginId = "amplify";
const routeModeKey = "mode";
const metricNamespace = "Tijdloze/LoadBalancer";
const metricName = "PrimaryOriginLatencyMs";
const metricDimensionName = "LoadBalancer";
const metricDimensionValue = "tijdloze";
const alarmName = "tijdloze-primary-origin-latency";

const routeStore = new aws.cloudfront.KeyValueStore("loadBalancerRouteMode", {
  name: "tijdloze-load-balancer-route-mode",
  comment: "Active origin selection mode for the tijdloze site",
});

const routeFunction = new aws.cloudfront.Function("loadBalancerRouteSelector", {
  name: "tijdloze-load-balancer-route-selector",
  comment: "Selects the primary or fallback origin from the circuit-breaker mode",
  runtime: "cloudfront-js-2.0",
  publish: true,
  keyValueStoreAssociations: [routeStore.arn],
  code: readFileSync("./src/route-selector.js", "utf8"),
});

const stateTable = new aws.dynamodb.Table("loadBalancerCircuitState", {
  name: "tijdloze-load-balancer-circuit-state",
  billingMode: "PAY_PER_REQUEST",
  hashKey: "id",
  attributes: [{ name: "id", type: "S" }],
});

const probeRole = new aws.iam.Role("loadBalancerProbeRole", {
  assumeRolePolicy: JSON.stringify({
    Version: "2012-10-17",
    Statement: [{
      Effect: "Allow",
      Principal: { Service: "lambda.amazonaws.com" },
      Action: "sts:AssumeRole",
    }],
  }),
});

const probeLogging = new aws.iam.RolePolicyAttachment("loadBalancerProbeLogging", {
  role: probeRole.name,
  policyArn: aws.iam.ManagedPolicy.AWSLambdaBasicExecutionRole,
});

const probePermissions = new aws.iam.RolePolicy("loadBalancerProbePermissions", {
  role: probeRole.id,
  policy: pulumi.all([routeStore.arn, stateTable.arn]).apply(([storeArn, tableArn]) => JSON.stringify({
    Version: "2012-10-17",
    Statement: [
      {
        Effect: "Allow",
        Action: ["cloudwatch:PutMetricData", "cloudwatch:DescribeAlarms"],
        Resource: "*",
      },
      {
        Effect: "Allow",
        Action: [
          "cloudfront-keyvaluestore:DescribeKeyValueStore",
          "cloudfront-keyvaluestore:GetKey",
          "cloudfront-keyvaluestore:PutKey",
        ],
        Resource: storeArn,
      },
      {
        Effect: "Allow",
        Action: ["dynamodb:GetItem", "dynamodb:PutItem"],
        Resource: tableArn,
      },
    ],
  })),
});

const primaryLatencyAlarm = new aws.cloudwatch.MetricAlarm("primaryOriginLatencyAlarm", {
  name: alarmName,
  alarmDescription: "Open the circuit after two consecutive one-minute primary-origin probes exceed 2 seconds.",
  namespace: metricNamespace,
  metricName,
  dimensions: {
    [metricDimensionName]: metricDimensionValue,
  },
  statistic: "Average",
  period: 60,
  evaluationPeriods: 2,
  datapointsToAlarm: 2,
  threshold: 2000,
  comparisonOperator: "GreaterThanThreshold",
  treatMissingData: "breaching",
});

const probeFunction = new aws.lambda.Function("loadBalancerProbe", {
  role: probeRole.arn,
  runtime: "nodejs26.x",
  handler: "monitor.handler",
  code: new pulumi.asset.FileArchive("./dist/lambda"),
  timeout: 15,
  memorySize: 256,
  reservedConcurrentExecutions: 1,
  environment: {
    variables: {
      ALARM_NAME: primaryLatencyAlarm.name,
      KVS_ARN: routeStore.arn,
      METRIC_DIMENSION_NAME: metricDimensionName,
      METRIC_DIMENSION_VALUE: metricDimensionValue,
      METRIC_NAME: metricName,
      METRIC_NAMESPACE: metricNamespace,
      PRIMARY_ORIGIN_URL: `https://${primaryOriginDomain}${primaryHealthCheckPath}`,
      ROUTE_MODE_KEY: routeModeKey,
      STATE_TABLE_NAME: stateTable.name,
    },
  },
}, {
  dependsOn: [probeLogging, probePermissions],
});

const probeSchedule = new aws.cloudwatch.EventRule("loadBalancerProbeSchedule", {
  description: "Probe the primary origin and advance the circuit-breaker state once per minute",
  scheduleExpression: "rate(1 minute)",
});

const probeInvocationPermission = new aws.lambda.Permission("allowScheduledLoadBalancerProbe", {
  action: "lambda:InvokeFunction",
  function: probeFunction.name,
  principal: "events.amazonaws.com",
  sourceArn: probeSchedule.arn,
});

new aws.cloudwatch.EventTarget("loadBalancerProbeTarget", {
  rule: probeSchedule.name,
  arn: probeFunction.arn,
}, {
  dependsOn: [probeInvocationPermission],
});

const alarmEventRule = new aws.cloudwatch.EventRule("primaryLatencyAlarmEvents", {
  description: "Update routing as soon as the primary latency alarm opens the circuit",
  eventPattern: pulumi.all([primaryLatencyAlarm.arn]).apply(([alarmArn]) => JSON.stringify({
    source: ["aws.cloudwatch"],
    "detail-type": ["CloudWatch Alarm State Change"],
    resources: [alarmArn],
    detail: {
      state: {
        value: ["ALARM"],
      },
    },
  })),
});

const alarmInvocationPermission = new aws.lambda.Permission("allowLatencyAlarmToInvokeProbe", {
  action: "lambda:InvokeFunction",
  function: probeFunction.name,
  principal: "events.amazonaws.com",
  sourceArn: alarmEventRule.arn,
});

new aws.cloudwatch.EventTarget("primaryLatencyAlarmTarget", {
  rule: alarmEventRule.name,
  arn: probeFunction.arn,
}, {
  dependsOn: [alarmInvocationPermission],
});

const distribution = new aws.cloudfront.Distribution("tijdlozeLoadBalancer", {
  enabled: true,
  comment: "Circuit breaker: primary tijdloze.rocks with Amplify fallback",
  isIpv6Enabled: true,
  origins: [
    {
      domainName: primaryOriginDomain,
      originId: primaryOriginId,
      customOriginConfig: {
        httpPort: 80,
        httpsPort: 443,
        originProtocolPolicy: "https-only",
        originSslProtocols: ["TLSv1.2"],
      },
    },
    {
      domainName: fallbackOriginDomain,
      originId: fallbackOriginId,
      customOriginConfig: {
        httpPort: 80,
        httpsPort: 443,
        originProtocolPolicy: "https-only",
        originSslProtocols: ["TLSv1.2"],
      },
    },
  ],
  defaultCacheBehavior: {
    targetOriginId: primaryOriginId,
    viewerProtocolPolicy: "redirect-to-https",
    allowedMethods: ["GET", "HEAD", "OPTIONS", "PUT", "POST", "PATCH", "DELETE"],
    cachedMethods: ["GET", "HEAD", "OPTIONS"],
    cachePolicyId: "4135ea2d-6df8-44a3-9df3-4b5a84be39ad",
    originRequestPolicyId: "b689b0a8-53d0-40ab-baf2-68738e2966ac",
    functionAssociations: [{
      eventType: "viewer-request",
      functionArn: routeFunction.arn,
    }],
  },
  restrictions: {
    geoRestriction: {
      restrictionType: "none",
    },
  },
  viewerCertificate: {
    cloudfrontDefaultCertificate: true,
  },
});

export const cloudFrontDomain = distribution.domainName;
export const cloudFrontUrl = pulumi.interpolate`https://${distribution.domainName}`;
export const primaryLatencyAlarmName = primaryLatencyAlarm.name;
