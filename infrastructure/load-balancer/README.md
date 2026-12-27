# Load balancer

This Pulumi project creates a CloudFront distribution with `tijdloze.rocks` as
the primary origin and the Amplify deployment as its fallback. It does not
create or change DNS records. Test by opening the exported `cloudFrontUrl`.

The CloudFront Function selects the origin before each request using a
circuit-breaker mode stored in CloudFront KeyValueStore. A Lambda probe runs
every minute from `eu-central-1`, measures time-to-first-byte for
`primaryHealthCheckPath`, and publishes a primary-only CloudWatch metric. Two
consecutive one-minute averages above 2 seconds open the circuit: all requests
go to Amplify. Missing probe data also opens the circuit. After at least 5
minutes and an OK alarm, 5% of clients are sent to the primary as a canary.
After 2 more minutes with the alarm still OK, all traffic returns to the
primary. A 5xx probe is treated as over-threshold.

This uses synthetic probes rather than CloudFront's aggregate OriginLatency
metric so the primary can still be checked while all viewer traffic is on
Amplify. The probe checks time-to-first-byte from `eu-central-1`, not every
viewer's latency. A slow in-flight viewer request is not retried; the circuit
changes the origin for subsequent requests. CloudFront KeyValueStore changes
take time to propagate to edge locations. Update `primaryOriginDomain` to the
site's direct hosting hostname before eventually pointing `tijdloze.rocks` at
CloudFront; otherwise the primary origin would loop back to the distribution.

Deploy from this directory:

```sh
npm ci
pulumi stack select --create testing
npm run build
pulumi up
```

The dynamic origin selector supports all standard HTTP methods. If the router
cannot read its state, it sends requests to Amplify to avoid adding load to the
primary.

The Lambda execution role needs CloudWatch metric/alarm access,
CloudFront-KeyValueStore read/write access, and access to the circuit-state
DynamoDB table. The Pulumi deployer also needs permission to create the
CloudFront Function/KeyValueStore, Lambda, EventBridge rule, alarm, table, and
their IAM role and policies.
