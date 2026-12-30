import * as aws from "@pulumi/aws";
import * as pulumi from "@pulumi/pulumi";

const coversBucket = new aws.s3.Bucket("covers", {
  forceDestroy: false,
});

const coversPublicAccess = new aws.s3.BucketPublicAccessBlock("coversPublicAccess", {
  bucket: coversBucket.id,
  blockPublicAcls: true,
  blockPublicPolicy: false,
  ignorePublicAcls: true,
  restrictPublicBuckets: false,
});

new aws.s3.BucketPolicy("coversPublicRead", {
  bucket: coversBucket.id,
  policy: coversBucket.arn.apply((bucketArn) => JSON.stringify({
    Version: "2012-10-17",
    Statement: [{
      Effect: "Allow",
      Principal: "*",
      Action: "s3:GetObject",
      Resource: `${bucketArn}/*`,
    }],
  })),
}, {
  dependsOn: [coversPublicAccess],
});

new aws.s3.BucketServerSideEncryptionConfiguration("coversEncryption", {
  bucket: coversBucket.id,
  rules: [{
    applyServerSideEncryptionByDefault: {
      sseAlgorithm: "AES256",
    },
  }],
});

const lambdaRole = new aws.iam.Role("coverServiceRole", {
  assumeRolePolicy: JSON.stringify({
    Version: "2012-10-17",
    Statement: [{
      Effect: "Allow",
      Principal: { Service: "lambda.amazonaws.com" },
      Action: "sts:AssumeRole",
    }],
  }),
});

new aws.iam.RolePolicyAttachment("coverServiceLogging", {
  role: lambdaRole.name,
  policyArn: aws.iam.ManagedPolicy.AWSLambdaBasicExecutionRole,
});

new aws.iam.RolePolicy("coverBucketAccess", {
  role: lambdaRole.id,
  policy: coversBucket.arn.apply((bucketArn) => JSON.stringify({
    Version: "2012-10-17",
    Statement: [
      {
        Effect: "Allow",
        Action: ["s3:GetObject", "s3:PutObject"],
        Resource: `${bucketArn}/*`,
      },
      {
        Effect: "Allow",
        Action: "s3:ListBucket",
        Resource: bucketArn,
      },
    ],
  })),
});

const coverFunction = new aws.lambda.Function("coverService", {
  role: lambdaRole.arn,
  runtime: "nodejs26.x",
  handler: "index.handler",
  code: new pulumi.asset.FileArchive("./dist/lambda"),
  timeout: 20,
  memorySize: 256,
  environment: {
    variables: {
      COVER_BUCKET: coversBucket.bucket,
    },
  },
});

const coverApi = new aws.apigatewayv2.Api("coverApi", {
  name: "tijdloze-cover-service",
  protocolType: "HTTP",
});

const coverIntegration = new aws.apigatewayv2.Integration("coverIntegration", {
  apiId: coverApi.id,
  integrationType: "AWS_PROXY",
  integrationUri: coverFunction.arn,
  integrationMethod: "POST",
  payloadFormatVersion: "2.0",
  timeoutMilliseconds: 20000,
});

const coverRoute = new aws.apigatewayv2.Route("coverRoute", {
  apiId: coverApi.id,
  routeKey: "GET /{proxy+}",
  target: pulumi.interpolate`integrations/${coverIntegration.id}`,
});

new aws.lambda.Permission("apiGatewayInvokeCover", {
  action: "lambda:InvokeFunction",
  function: coverFunction.name,
  principal: "apigateway.amazonaws.com",
  sourceArn: pulumi.interpolate`${coverApi.executionArn}/*/GET/*`,
});

new aws.apigatewayv2.Stage("coverStage", {
  apiId: coverApi.id,
  name: "$default",
  autoDeploy: true,
  defaultRouteSettings: {
    throttlingBurstLimit: 1000,
    throttlingRateLimit: 5000,
  },
}, {
  dependsOn: [coverRoute],
});

export const coverServiceUrl = coverApi.apiEndpoint;
export const coverImagesUrl = coversBucket.bucketRegionalDomainName.apply(
  (domain) => `https://${domain}`,
);
