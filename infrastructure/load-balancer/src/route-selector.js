import cf from "cloudfront";

const kvs = cf.kvs();
const primaryOriginId = "tijdlozeRocks";
const fallbackOriginId = "amplify";

function bucketForClient(clientIp) {
  let hash = 0;
  for (let index = 0; index < clientIp.length; index += 1) {
    hash = (hash * 31 + clientIp.charCodeAt(index)) % 100;
  }
  return hash;
}

async function handler(event) {
  const request = event.request;
  let mode;

  try {
    mode = await kvs.get("mode");
  } catch (error) {
    console.log("Could not read circuit-breaker state; using the fallback origin.");
    cf.selectRequestOriginById(fallbackOriginId);
    return request;
  }

  const usePrimary = mode === "primary" ||
    (mode === "canary" && bucketForClient(request.clientIp) < 5);
  cf.selectRequestOriginById(usePrimary ? primaryOriginId : fallbackOriginId);
  return request;
}
