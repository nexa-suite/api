import { readFileSync, lstatSync } from 'node:fs';
import { join } from 'node:path';
import { setTimeout as sleep } from 'node:timers/promises';

const fixtureDirectory = process.argv[2];
const pattern = process.argv[3] ?? 'staggered';
const stages = (process.env.NEXA_LOCAL_CAPACITY_LEVELS ?? '20,50,100').split(',').map(Number);
const stageSeconds = 20;
const actionIntervalMs = 750;

function privateFile(name) {
  const path = join(fixtureDirectory, name);
  const stat = lstatSync(path);
  if (!stat.isFile() || stat.uid !== process.getuid() || (stat.mode & 0o077)) {
    throw new Error(`Expected a private fixture file named ${name}`);
  }
  return readFileSync(path, 'utf8');
}

function fixtureConfiguration() {
  if (!fixtureDirectory || !['staggered', 'burst'].includes(pattern) || process.argv.length > 4) {
    throw new Error('Usage: node ops/load/local-read-capacity.mjs <fixture-directory> [staggered|burst]');
  }
  if (stages.some((clients) => !Number.isInteger(clients) || clients < 1 || clients > 200)) {
    throw new Error('NEXA_LOCAL_CAPACITY_LEVELS must contain comma-separated integers from 1 to 200');
  }
  privateFile('runner.json');
  const values = new Map();
  for (const line of privateFile('fixture.properties').split(/\r?\n/)) {
    const separator = line.indexOf('=');
    if (separator < 1 || line.startsWith('#')) continue;
    values.set(line.slice(0, separator), line.slice(separator + 1).replace(/\\([:=#!\\])/g, '$1'));
  }
  for (const key of ['api-base-url', 'owner-email', 'buyer-email', 'fixture-password',
    'workspace-slug-a', 'workspace-slug-b', 'catalog-marker-a', 'catalog-marker-b']) {
    if (!values.get(key)) throw new Error(`Fixture configuration is missing ${key}`);
  }
  if (!/^http:\/\/127\.0\.0\.1:\d{1,5}$/.test(values.get('api-base-url'))) {
    throw new Error('The capacity probe requires the disposable loopback API');
  }
  return values;
}

async function signIn(config, emailKey, workspaceKey, surface) {
  const response = await fetch(config.get('api-base-url') + '/api/v1/authentication/sign-in', {
    method: 'POST',
    redirect: 'error',
    signal: AbortSignal.timeout(10_000),
    headers: { 'X-Nexa-Client': 'NATIVE', 'X-Nexa-Surface': surface, 'Content-Type': 'application/json' },
    body: JSON.stringify({
      identifier: config.get(emailKey),
      password: config.get('fixture-password'),
      workspaceSlug: config.get(workspaceKey),
      surface,
    }),
  });
  if (response.status !== 200) throw new Error(`${emailKey} sign-in returned HTTP ${response.status}`);
  const { accessToken } = await response.json();
  if (!accessToken) throw new Error(`${emailKey} did not return an access token`);
  return { Authorization: `Bearer ${accessToken}`, 'X-Nexa-Client': 'NATIVE', 'X-Nexa-Surface': surface };
}

async function checkedRead(baseUrl, action) {
  const start = performance.now();
  let status = 'transport_error';
  try {
    const response = await fetch(baseUrl + action.path, {
      headers: action.headers, redirect: 'error', signal: AbortSignal.timeout(5_000),
    });
    const body = await response.text();
    status = String(response.status);
    if (status === '200' && action.expected && !body.includes(action.expected)) {
      status = 'unexpected_content';
    }
  } catch (error) {
    if (error.name === 'TimeoutError') status = 'timeout';
  }
  return { route: action.name, status, milliseconds: performance.now() - start };
}

function summarize(samples) {
  const statuses = {};
  const durations = [];
  for (const sample of samples) {
    statuses[sample.status] = (statuses[sample.status] || 0) + 1;
    if (sample.status === '200') durations.push(sample.milliseconds);
  }
  durations.sort((left, right) => left - right);
  const percentile = (fraction) => durations.length
    ? Math.round(durations[Math.ceil(durations.length * fraction) - 1])
    : null;
  return { requests: samples.length, statuses, p50Ms: percentile(.50), p95Ms: percentile(.95),
    p99Ms: percentile(.99) };
}

async function runStage(baseUrl, actions, clients) {
  const samples = [];
  const start = performance.now();
  const deadline = start + stageSeconds * 1000;
  await Promise.all(Array.from({ length: clients }, async (_, client) => {
    if (pattern === 'staggered') await sleep(Math.floor(client * actionIntervalMs / clients));
    for (let turn = client; performance.now() < deadline; turn++) {
      const requestStart = performance.now();
      samples.push(await checkedRead(baseUrl, actions[turn % actions.length]));
      await sleep(Math.max(0, actionIntervalMs - (performance.now() - requestStart)));
    }
  }));
  return {
    pattern,
    clients,
    throughputPerSecond: Number((samples.length / ((performance.now() - start) / 1000)).toFixed(1)),
    ...summarize(samples),
    routes: Object.fromEntries(actions.map(({ name }) => [
      name, summarize(samples.filter((sample) => sample.route === name)),
    ])),
  };
}

async function main() {
  const config = fixtureConfiguration();
  const baseUrl = config.get('api-base-url');
  const ownerA = await signIn(config, 'owner-email', 'workspace-slug-a', 'PLATFORM');
  const ownerB = await signIn(config, 'owner-email', 'workspace-slug-b', 'PLATFORM');
  const buyer = await signIn(config, 'buyer-email', 'workspace-slug-a', 'PORTAL');
  const actions = [
    { name: 'catalog-tenant-a', path: '/api/v1/catalog-items/CAT-0002', headers: ownerA,
      expected: config.get('catalog-marker-a') },
    { name: 'catalog-tenant-b', path: '/api/v1/catalog-items/CAT-0002', headers: ownerB,
      expected: config.get('catalog-marker-b') },
    { name: 'platform-clients', path: '/api/v1/client-accounts?page=0&size=10', headers: ownerA },
    { name: 'platform-documents', path: '/api/v1/business-documents?page=0&size=10', headers: ownerA },
    { name: 'buyer-catalog', path: '/api/v1/catalog/products?page=0&size=10', headers: buyer },
    { name: 'buyer-orders', path: '/api/v1/sales-orders?page=0&size=10', headers: buyer },
  ];
  for (const action of actions) {
    const sample = await checkedRead(baseUrl, action);
    if (sample.status !== '200') throw new Error(`Warmup ${action.name} failed: ${sample.status}`);
  }
  for (const clients of stages) {
    const result = await runStage(baseUrl, actions, clients);
    console.log(JSON.stringify(result));
    if (result.statuses['200'] !== result.requests) process.exitCode = 1;
  }
}

main().catch((error) => {
  console.error(error.message);
  process.exitCode = 1;
});
