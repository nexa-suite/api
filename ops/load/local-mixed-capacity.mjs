import { randomInt, randomUUID } from 'node:crypto';
import { closeSync, constants, fstatSync, openSync, readFileSync } from 'node:fs';
import { join } from 'node:path';
import { setTimeout as sleep } from 'node:timers/promises';

const cadenceMs = 750;
const workspaceRole = ['SALES', 'SALES', 'SALES', 'BUSINESS_OPERATIONS_MANAGER', 'WAREHOUSE'];
const successStatus = '200';
const enduranceSeconds = 120;
const maximumClients = 100;

function readPrivateFile(directory, name) {
  const descriptor = openSync(join(directory, name), constants.O_RDONLY | constants.O_NOFOLLOW);
  try {
    const info = fstatSync(descriptor);
    if (!info.isFile() || info.uid !== process.getuid() || (info.mode & 0o077) !== 0) {
      throw new Error(`Expected a private fixture file named ${name}`);
    }
    return readFileSync(descriptor, 'utf8');
  } finally {
    closeSync(descriptor);
  }
}

function loadConfiguration() {
  const directory = process.argv[2];
  const clients = Number(process.argv[3] ?? maximumClients);
  const duration = Number(process.argv[4] ?? enduranceSeconds);
  const burst = process.argv[5] === '--burst';
  if (!directory || !Number.isInteger(clients) || clients < 2 || clients > maximumClients ||
      !Number.isInteger(duration) || duration < 5 || duration > 300 || process.argv.length > (burst ? 6 : 5)) {
    throw new Error('Usage: node ops/load/local-mixed-capacity.mjs <fixture-directory> [2–100 clients] [5–300 seconds] [--burst]');
  }
  const runner = JSON.parse(readPrivateFile(directory, 'runner.json'));
  if (!Number.isInteger(runner.pid) || runner.pid < 2) throw new Error('Invalid disposable fixture runner');
  process.kill(runner.pid, 0);
  const fields = new Map();
  for (const line of readPrivateFile(directory, 'fixture.properties').split(/\r?\n/u)) {
    const separator = line.indexOf('=');
    if (separator > 0 && !line.startsWith('#')) {
      fields.set(line.slice(0, separator), line.slice(separator + 1).replace(/\\([\\:=#! ])/gu, '$1'));
    }
  }
  const origin = fields.get('api-base-url');
  if (!/^http:\/\/127\.0\.0\.1:\d{1,5}$/u.test(origin) || !URL.canParse(origin) ||
      fields.get('capacity-actor-count') !== String(maximumClients)) {
    throw new Error('Start the loopback disposable fixture with --capacity-actors');
  }
  for (const key of ['fixture-password', 'workspace-slug-a', 'workspace-slug-b', 'tenant-a-id',
    'tenant-b-id', 'catalog-marker-a', 'catalog-marker-b']) {
    if (!fields.get(key)) throw new Error(`Fixture is missing ${key}`);
  }
  if (fields.get('tenant-a-id') === fields.get('tenant-b-id') ||
      fields.get('catalog-marker-a') === fields.get('catalog-marker-b')) {
    throw new Error('The fixture must contain two distinct tenants and catalog markers');
  }
  return { origin, clients, duration, fields, burst };
}

async function request(origin, path, { method = 'GET', token, etag, body } = {}) {
  const response = await fetch(`${origin}/api/v1${path}`, {
    method,
    redirect: 'error',
    signal: AbortSignal.timeout(8000),
    headers: {
      'X-Nexa-Client': 'NATIVE',
      'X-Nexa-Surface': 'PLATFORM',
      ...(token ? { Authorization: `Bearer ${token}` } : {}),
      ...(etag ? { 'If-Match': etag } : {}),
      ...(body ? { 'Content-Type': 'application/json' } : {}),
    },
    body: body ? JSON.stringify(body) : undefined,
  });
  return {
    status: response.status,
    body: await response.json().catch(() => null),
    etag: response.headers.get('etag'),
  };
}

function expectStatus(action, response, status) {
  if (response.status !== status) {
    const code = response.body?.code;
    const detail = typeof code === 'string' && /^[A-Z0-9_]+$/u.test(code) ? ` (${code})` : '';
    throw new Error(`${action} returned HTTP ${response.status}${detail}`);
  }
}

async function createActor(config, index, runId, taxBase) {
  const tenant = index % 2 === 0 ? 'a' : 'b';
  const role = workspaceRole[index % workspaceRole.length];
  const login = await request(config.origin, '/authentication/sign-in', {
    method: 'POST',
    body: {
      identifier: `capacity-${index}@example.test`,
      password: config.fields.get('fixture-password'),
      workspaceSlug: config.fields.get(`workspace-slug-${tenant}`),
      surface: 'PLATFORM',
    },
  });
  expectStatus('Capacity sign-in', login, 200);
  const token = login.body?.accessToken;
  if (!token) throw new Error('Sign-in returned no token');
  const session = await request(config.origin, '/session', { token });
  expectStatus('Capacity session', session, 200);
  if (!session.body?.user?.userId || !session.body?.membership?.membershipId ||
      session.body.tenant?.tenantId !== config.fields.get(`tenant-${tenant}-id`) ||
      !session.body.membership.roles?.includes(role)) {
    throw new Error('A session did not resolve to its expected tenant and role');
  }

  const actor = {
    tenant, role, token,
    userId: session.body.user.userId,
    membership: session.body.membership.membershipId,
    marker: config.fields.get(`catalog-marker-${tenant}`),
    label: `Capacity ${runId} ${index}`,
  };
  if (role === 'SALES') {
    const account = await request(config.origin, '/client-accounts', {
      method: 'POST', token,
      body: {
        code: `LOAD-${runId}-${index}`,
        businessName: actor.label,
        commercialName: actor.label,
        countryCode: 'PE',
        taxType: 'RUC',
        taxValue: String(taxBase + index),
        segment: 'Restaurant',
        contactPerson: 'Disposable fixture',
        contactEmail: `capacity-${runId}-${index}@example.test`,
        phone: '+51999999999',
        deliveryProfile: 'Capacity fixture',
        paymentCondition: 'cash',
      },
    });
    expectStatus('Capacity account creation', account, 201);
    if (!account.etag || !account.body?.id || account.body.salesOwnerMembershipId !== actor.membership) {
      throw new Error('Capacity account did not belong to its Sales session');
    }
    actor.writePath = `/client-accounts/${account.body.id}`;
    actor.accountId = account.body.id;
    actor.etag = account.etag;
  } else {
    actor.writePath = '/me/profile';
    const profile = await request(config.origin, actor.writePath, { token });
    expectStatus('Capacity profile', profile, 200);
    if (!profile.etag) throw new Error('Capacity profile is missing its version');
    actor.etag = profile.etag;
  }
  return actor;
}

function actionFor(actor, sequence) {
  const cycle = sequence % 8;
  if (cycle === 0) {
    const sales = actor.role === 'SALES';
    const label = `${actor.label} revision ${sequence}`;
    const field = sales ? 'commercialName' : 'displayName';
    return {
      name: sales ? 'update-customer' : 'update-profile',
      path: actor.writePath,
      method: 'PATCH',
      body: sales ? { commercialName: label } : {
        displayName: label, preferredLanguage: 'es', timezone: 'America/Lima',
      },
      verify: (response) => response.body?.[field] === label &&
        (!sales || response.body.id === actor.accountId) &&
        Boolean(response.etag && response.etag !== actor.etag),
    };
  }
  if (cycle % 2 === 1) {
    return {
      name: `catalog-tenant-${actor.tenant}`,
      path: '/catalog-items/CAT-0002',
      verify: (response) => response.body?.itemName === actor.marker,
    };
  }
  if (cycle === 2 && actor.role !== 'WAREHOUSE') {
    return {
      name: 'list-orders',
      path: '/sales-orders?page=0&size=10',
      verify: (response) => Array.isArray(response.body?.items),
    };
  }
  if (cycle === 4 && actor.role === 'SALES') {
    return {
      name: 'read-customer',
      path: actor.writePath,
      verify: (response) => response.body?.id === actor.accountId &&
        response.body?.salesOwnerMembershipId === actor.membership,
    };
  }
  return {
    name: 'notifications',
    path: '/notifications?limit=10',
    verify: (response) => Array.isArray(response.body?.items),
  };
}

async function perform(origin, actor, action) {
  const start = performance.now();
  let status = 'transport_error';
  try {
    const result = await request(origin, action.path, {
      token: actor.token,
      method: action.method,
      etag: action.method ? actor.etag : undefined,
      body: action.body,
    });
    status = String(result.status);
    if (status === successStatus) {
      if (!action.verify(result)) status = 'unexpected_content';
      else if (action.method) actor.etag = result.etag;
    }
  } catch (error) {
    if (error.name === 'TimeoutError') status = 'timeout';
  }
  return { route: action.name, status, write: Boolean(action.method), milliseconds: performance.now() - start };
}

async function stage(config, actors, seconds, startSequence) {
  const samples = [];
  let missed = 0;
  let inFlight = 0;
  let peakInFlight = 0;
  const start = performance.now();
  const durationMs = seconds * 1000;
  await Promise.all(actors.map(async (actor, index) => {
    const offset = config.burst ? 0 : index * cadenceMs / actors.length;
    const slots = Math.ceil((durationMs - offset) / cadenceMs);
    let sequence = startSequence + index;
    for (let slot = 0; slot < slots;) {
      const scheduled = start + offset + slot * cadenceMs;
      await sleep(Math.max(0, scheduled - performance.now()));
      const late = performance.now() - scheduled;
      if (late >= cadenceMs) {
        const skipped = Math.min(Math.floor(late / cadenceMs), slots - slot);
        missed += skipped;
        slot += skipped;
        sequence += skipped;
        continue;
      }
      inFlight++;
      peakInFlight = Math.max(peakInFlight, inFlight);
      samples.push(await perform(config.origin, actor, actionFor(actor, sequence++)));
      inFlight--;
      slot++;
    }
  }));
  return { samples, missed, peakInFlight, elapsed: Math.max(seconds, (performance.now() - start) / 1000) };
}

function summarize(samples) {
  const statuses = {};
  const times = [];
  for (const sample of samples) {
    statuses[sample.status] = (statuses[sample.status] ?? 0) + 1;
    if (sample.status === successStatus) times.push(sample.milliseconds);
  }
  times.sort((a, b) => a - b);
  const percentile = (target) => times.length ? Math.round(times[Math.ceil(times.length * target) - 1]) : null;
  return { requests: samples.length, statuses, p50Ms: percentile(.5), p95Ms: percentile(.95), p99Ms: percentile(.99) };
}

async function main() {
  const config = loadConfiguration();
  const runId = randomUUID().slice(0, 8);
  const taxBase = 20_000_000_000 + randomInt(999_999_900);
  const actors = [];
  for (let offset = 0; offset < config.clients; offset += 5) {
    actors.push(...await Promise.all(Array.from({ length: Math.min(5, config.clients - offset) },
      (_, index) => createActor(config, offset + index, runId, taxBase))));
  }
  for (const field of ['userId', 'membership', 'token']) {
    if (new Set(actors.map(actor => actor[field])).size !== actors.length) {
      throw new Error('Expected distinct identities, memberships and authenticated sessions');
    }
  }
  const warmup = await stage(config, actors, 8, 0);
  const warmupErrors = warmup.samples.filter(sample => sample.status !== successStatus);
  if (warmupErrors.length) {
    console.error(JSON.stringify(Object.fromEntries([...new Set(warmupErrors.map(sample => sample.route))]
      .map(route => [route, summarize(warmupErrors.filter(sample => sample.route === route))]))));
    throw new Error('The mixed load warmup did not match the API contracts');
  }
  console.error(`Measuring ${actors.length} sessions for ${config.duration} seconds`);
  const { samples, missed, peakInFlight, elapsed } = await stage(config, actors, config.duration, 1024);
  const reads = summarize(samples.filter(sample => !sample.write));
  const writes = summarize(samples.filter(sample => sample.write));
  const totals = summarize(samples);
  const routes = Object.fromEntries([...new Set(samples.map(sample => sample.route))]
    .map(route => [route, summarize(samples.filter(sample => sample.route === route))]));
  const checks = {
    allResponsesValid: totals.statuses[successStatus] === totals.requests,
    noMissedActions: missed === 0,
    burstReachedTarget: !config.burst || peakInFlight === actors.length,
    readP95Within350ms: reads.p95Ms !== null && reads.p95Ms <= 350,
    writeP95Within800ms: writes.p95Ms !== null && writes.p95Ms <= 800,
  };
  console.log(JSON.stringify({
    checks,
    pattern: config.burst ? 'burst' : 'staggered',
    independentSessions: actors.length,
    peakInFlight,
    durationSeconds: config.duration,
    missedActions: missed,
    throughputPerSecond: Number((samples.length / elapsed).toFixed(1)),
    totals, reads, writes, routes,
  }));
  if (!Object.values(checks).every(Boolean)) process.exitCode = 1;
}

main().catch(error => {
  console.error(error.message);
  process.exitCode = 1;
});
