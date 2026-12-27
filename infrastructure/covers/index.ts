import * as aws from "@pulumi/aws";
import * as pulumi from "@pulumi/pulumi";

const coversBucket = new aws.s3.Bucket("covers", {
  forceDestroy: false,
});

new aws.s3.BucketPublicAccessBlock("coversPublicAccess", {
  bucket: coversBucket.id,
  blockPublicAcls: true,
  blockPublicPolicy: true,
  ignorePublicAcls: true,
  restrictPublicBuckets: true,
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

const coverFunctionUrl = new aws.lambda.FunctionUrl("coverServiceUrl", {
  functionName: coverFunction.name,
  authorizationType: "NONE",
});

new aws.lambda.Permission("publicCoverServiceUrl", {
  action: "lambda:InvokeFunctionUrl",
  function: coverFunction.name,
  principal: "*",
  functionUrlAuthType: "NONE",
});

new aws.lambda.Permission("publicCoverServiceInvoke", {
  action: "lambda:InvokeFunction",
  function: coverFunction.name,
  principal: "*",
  invokedViaFunctionUrl: true,
});

export const coverServiceUrl = coverFunctionUrl.functionUrl;
