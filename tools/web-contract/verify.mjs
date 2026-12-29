import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { mkdtempSync, readFileSync, readdirSync, rmSync, rmdirSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';

const root = fileURLToPath(new URL('../../', import.meta.url));
const redocly = fileURLToPath(new URL('./node_modules/@redocly/cli/bin/cli.js', import.meta.url));
const config = fileURLToPath(new URL('./redocly.yaml', import.meta.url));
const contract = 'docs/contratos/web/openapi.yaml';
const examplesDirectory = join(root, 'docs/contratos/web/ejemplos');

function runRedocly(command, options = []) {
  const args = [redocly, command, '--config', config, contract, ...options];
  const result = spawnSync(process.execPath, args, { cwd: root, stdio: 'inherit' });
  if (result.error) throw result.error;
  assert.equal(result.status, 0, `Redocly ${command} falló`);
}

function readJson(path) {
  return JSON.parse(readFileSync(path, 'utf8'));
}

function verifyAccess(examples, { paths, components }) {
  const chassis = examples['machines-authorized'].value.items[0].chassis;
  assert.match(chassis, /^0[0-9]+$/, 'La máquina del escenario conserva los ceros iniciales');
  assert.equal(examples['machine-detail'].value.chassis, chassis);
  assert.deepEqual(examples['machines-empty'].value.items, []);

  const token = examples['csrf-token'].value.token;
  assert.equal(examples['csrf-header'].value, token);
  const logoutToken = examples['csrf-logout-token'].value.token;
  assert.equal(examples['csrf-logout-header'].value, logoutToken);
  assert.notEqual(logoutToken, token);

  const [cookie, ...cookieAttributes] = examples['session-cookie'].value.split(';').map(attribute => attribute.trim());
  assert.match(cookie, /^PFC_SESSION=.+$/);
  for (const attribute of ['Path=/api/v1', 'Secure', 'HttpOnly', 'SameSite=Lax']) {
    assert.ok(cookieAttributes.includes(attribute), `La cookie de sesión declara ${attribute}`);
  }
  const [clearedCookie, ...clearedAttributes] = examples['session-cleared-cookie'].value.split(';')
    .map(attribute => attribute.trim());
  assert.equal(clearedCookie, 'PFC_SESSION=');
  assert.deepEqual(new Set(clearedAttributes), new Set([...cookieAttributes, 'Max-Age=0']));
  assert.ok(!cookieAttributes.some(attribute => /^(Expires|Max-Age)=/i.test(attribute)));

  const session = paths['/auth/session'];
  const activity = paths['/auth/session/activity'].post;
  const restore = paths['/auth/session/restore'].post;
  assert.deepEqual(activity.parameters, session.delete.parameters);
  assert.deepEqual(restore.parameters, session.post.parameters);
  for (const operation of [session.get, activity, restore]) {
    assert.equal(operation.requestBody, undefined);
    for (const status of [200, 401, 403]) assert.ok(operation.responses[status]);
  }
  assert.ok(session.post.responses[204]);
  assert.equal(components.schemas.LoginRequest.properties.rememberMe.default, false);
  assert.deepEqual(examples['login-remember-request'].value, { ...examples['login-request'].value, rememberMe: true });

  const basic = examples['session-state'].value;
  const remembered = examples['session-remembered'].value;
  const restored = examples['session-restored'].value;
  const hour = 3600 * 1000;
  for (const state of [basic, remembered, restored]) {
    assert.equal(Date.parse(state.expiresAt) - Date.parse(state.serverTime), 4 * hour);
    assert.equal(Date.parse(state.absoluteExpiresAt) - Date.parse(state.serverTime), 12 * hour);
  }
  assert.equal(basic.rememberUntil, null);
  assert.notEqual(basic.identity, remembered.identity);
  assert.equal(restored.identity, remembered.identity);
  assert.equal(restored.accountIdentity, remembered.accountIdentity);
  assert.equal(restored.rememberUntil, remembered.rememberUntil);
  assert.ok(Date.parse(restored.serverTime) > Date.parse(remembered.absoluteExpiresAt));
  const lifetime = Date.parse(remembered.rememberUntil) - Date.parse(remembered.serverTime);
  assert.equal(lifetime, 30 * 24 * hour);
  for (const [name, seconds] of [['remember-cookie', lifetime / 1000], ['remember-cleared-cookie', 0]]) {
    const [value, ...attributes] = examples[name].value.split('; ');
    assert.match(value, seconds ? /^PFC_REMEMBER=.+$/ : /^PFC_REMEMBER=$/);
    assert.deepEqual(new Set(attributes), new Set([
      'Path=/api/v1/auth', 'Secure', 'HttpOnly', 'SameSite=Lax', 'Max-Age=' + seconds,
    ]));
  }
}

function verifyMeasurements(examples, parameters) {
  const rpmFirst = examples['history-rpm-page-1'].value;
  const rpmSecond = examples['history-rpm-page-2'].value;
  const coolantPage = examples['history-coolant'].value;
  const latest = examples['latest-normal'].value;
  const rpm = [...rpmFirst.items, ...rpmSecond.items];
  const coolant = coolantPage.items;

  for (const page of [rpmFirst, rpmSecond, coolantPage]) {
    assert.equal(page.asOf, latest.asOf, 'Las series y el detalle usan el mismo corte');
    assert.equal(page.total, 10);
  }
  assert.deepEqual([rpmFirst.page, rpmSecond.page, coolantPage.page], [1, 2, 1]);
  for (const page of [rpmFirst, rpmSecond, coolantPage]) {
    assert.equal(page.items.length, page.size, 'La corrida principal cubre páginas completas');
  }
  assert.equal(rpmFirst.size, rpmSecond.size);
  assert.equal(rpm.length, 10);
  assert.equal(coolant.length, 10);
  assert.equal(new Set([...rpm, ...coolant].map(record => record.recordId)).size, 20);

  const from = Date.parse(parameters.From.example);
  const to = Date.parse(parameters.To.example);
  const instants = rpm.map(record => record.occurredAt);
  assert.equal(Date.parse(instants[0]), from);
  assert.ok(instants.every(instant => Date.parse(instant) >= from && Date.parse(instant) < to));
  assert.deepEqual(coolant.map(record => record.occurredAt), instants);
  for (let index = 1; index < instants.length; index += 1) {
    assert.equal(Date.parse(instants[index]) - Date.parse(instants[index - 1]), 60_000);
  }

  for (const [series, definitionId, unit] of [
    [rpm, 'engine.rpm', 'rpm'],
    [coolant, 'engine.coolant_temperature', '°C'],
  ]) {
    for (const record of series) {
      assert.equal(record.definitionId, definitionId);
      assert.equal(record.unit, unit);
      assert.equal(record.quality, 'VALID');
      assert.ok(Date.parse(record.receivedAt) >= Date.parse(record.occurredAt));
      assert.ok(Date.parse(record.receivedAt) <= Date.parse(latest.asOf));
    }
  }

  assert.equal(rpm[0].value, 0, 'Un cero medido se conserva como valor válido');
  assert.deepEqual(latest.items.map(item => item.measurement), [rpm.at(-1), coolant.at(-1)]);
  const invalid = examples['latest-invalid'].value.items[0].measurement;
  assert.equal(invalid.quality, 'INVALID');
  assert.equal(invalid.value, null);
  assert.ok(examples['latest-stale'].value.items.some(
    item => item.measurement.quality === 'VALID' && item.freshness === 'STALE',
  ));
  const empty = examples['history-empty'].value;
  assert.equal(empty.total, 0);
  assert.deepEqual(empty.items, []);
}

function verifyLateRecord(examples) {
  const before = examples['history-before-late-confirmation'].value;
  const after = examples['history-late-record'].value;
  const [late, recent] = after.items;
  assert.deepEqual(before.items, [recent], 'El corte temprano excluye la confirmación posterior');
  assert.equal(before.total, 1);
  assert.equal(after.total, 2);
  assert.ok(Date.parse(late.occurredAt) < Date.parse(recent.occurredAt));
  assert.ok(Date.parse(recent.receivedAt) < Date.parse(late.receivedAt));
  assert.ok(Date.parse(late.receivedAt) <= Date.parse(before.asOf));
  assert.ok(Date.parse(before.asOf) < Date.parse(after.asOf));
  assert.notEqual(late.context.sourceId, recent.context.sourceId);
  assert.notEqual(late.context.appliedConfigVersion, recent.context.appliedConfigVersion);
  assert.deepEqual(examples['latest-after-late-record'].value.items[0].measurement, recent);
}

function verifyWorkSessions(examples, paths) {
  const station = name => readJson(join(root, 'docs/contratos/sesiones/ejemplos', name + '.json'));
  const web = name => examples['work-session-' + name].value;
  const base = '/machines/{chassis}/work-sessions';
  for (const suffix of ['', '/latest', '/{workSessionId}', '/{workSessionId}/measurements/latest',
    '/{workSessionId}/measurements/history']) {
    const { get } = paths[base + suffix];
    assert.ok(get.parameters.some(parameter => parameter.$ref === '#/components/parameters/AsOf'));
    for (const code of [200, 400, 401, 403, 500]) assert.ok(get.responses[code]);
    if (suffix.includes('{workSessionId}')) assert.ok(get.responses[404]);
  }

  const [start, data] = station('primer-ciclo').records;
  const [next] = station('nuevo-encendido').records;
  const [end] = station('cierre-tardio').records;
  const activity = station('actividad');
  const records = [start, data, end, next];
  assert.equal(new Set(records.map(record => record.recordId)).size, 4);
  assert.deepEqual(records.map(record => record.sequence), [1, 2, 3, 4]);
  assert.deepEqual(records.map(record => record.kind), ['EVENT', 'DATA', 'EVENT', 'EVENT']);
  assert.deepEqual(records.map(record => record.definitionId),
    ['station.session.started', 'engine.rpm', 'station.session.ended', 'station.session.started']);
  for (const record of records) {
    assert.equal(record.schemaVersion, 2);
    assert.equal(record.timeValidity, 'VALID');
    assert.ok(Number.isFinite(Date.parse(record.occurredAt)) && record.occurredAt.endsWith('Z'));
    if (record.kind === 'EVENT') assert.deepEqual(record.payload, {});
    assert.equal(record.instanceId, examples['machine-detail'].value.chassis);
    assert.equal(record.producerId, activity.producerId);
    assert.equal(record.sessionSequence, record === next ? 2 : 1);
    assert.equal(record.workSessionId, record === next ? activity.workSessionId : start.workSessionId);
  }
  assert.notEqual(start.workSessionId, next.workSessionId);
  assert.equal(activity.instanceId, next.instanceId);
  assert.equal(activity.sessionSequence, next.sessionSequence);
  assert.ok(Number.isInteger(activity.activitySequence) && activity.activitySequence > 0);
  assert.deepEqual(station('respuesta-reenvio').results,
    [{ recordId: end.recordId, status: 'ALREADY_STORED', storageClass: 'OPERATIONAL' }]);

  const list = web('list');
  for (const name of ['latest', 'detail', 'readings', 'history', 'empty']) {
    assert.equal(web(name).asOf, list.asOf);
  }
  const current = web('latest').session;
  const previous = web('detail').session;
  assert.deepEqual(list.items, [current, previous]);
  assert.equal(list.total, 2);
  assert.equal(web('none').session, null);
  assert.deepEqual(current, { workSessionId: next.workSessionId, status: 'IN_PROGRESS',
    startedAt: next.occurredAt, endedAt: null, durationSeconds: null });
  assert.deepEqual(web('empty').items, []);
  assert.equal(web('empty').total, 0);
  const received = Date.parse('2026-01-15T12:10:00Z');
  assert.ok(Date.parse(activity.sentAt) <= received && received <= Date.parse(list.asOf));
  assert.equal(Date.parse(web('unconfirmed').asOf) - received, 60 * 60_000);
  assert.deepEqual(web('unconfirmed').session, { ...current, status: 'END_UNCONFIRMED' });

  const history = web('history');
  const [sample] = history.items;
  assert.equal(history.total, 1);
  assert.equal(history.items.length, 1);
  assert.deepEqual(web('readings').items.map(item => item.measurement), history.items);
  for (const key of ['recordId', 'definitionId', 'occurredAt']) assert.equal(sample[key], data[key]);
  assert.deepEqual(data.payload, { value: sample.value, unit: sample.unit, quality: sample.quality });
  assert.equal(sample.value, 0);
  assert.equal(sample.context.appliedConfigVersion, data.appliedConfigVersion);
  assert.ok(Date.parse(sample.receivedAt) <= Date.parse(list.asOf));
  const closedAt = instant => ({
    workSessionId: start.workSessionId, status: 'FINISHED', startedAt: start.occurredAt,
    endedAt: instant, durationSeconds: (Date.parse(instant) - Date.parse(start.occurredAt)) / 1000,
  });
  assert.deepEqual(previous, closedAt(sample.occurredAt), 'La muestra del cierre integra la sesión');
  assert.ok(Date.parse(sample.occurredAt) < Date.parse(end.occurredAt));
  assert.ok(Date.parse(end.occurredAt) < Date.parse(next.occurredAt));
  assert.ok(Date.parse(list.asOf) < Date.parse(web('corrected').asOf));
  assert.deepEqual(web('corrected').session, closedAt(end.occurredAt));
  const onlyStart = web('unknown-duration').session;
  assert.equal(onlyStart.status, 'FINISHED');
  assert.ok(onlyStart.startedAt);
  assert.equal(onlyStart.endedAt, onlyStart.startedAt);
  assert.equal(onlyStart.durationSeconds, null);
  assert.equal(web('partial').session.status, 'FINISHED');
  assert.ok(web('partial').session.endedAt);
  assert.equal(web('partial').session.startedAt, null);
  assert.equal(web('partial').session.durationSeconds, null);
}

runRedocly('lint');

const output = mkdtempSync(join(tmpdir(), 'pfc-web-contract-'));
const bundlePath = join(output, 'openapi.json');

try {
  runRedocly('bundle', ['--output', bundlePath]);
  const bundle = readJson(bundlePath);
  const examples = Object.fromEntries(
    readdirSync(examplesDirectory)
      .filter(name => name.endsWith('.json'))
      .map(name => [name.slice(0, -5), readJson(join(examplesDirectory, name))]),
  );
  assert.deepEqual(bundle.components.examples, examples, 'El contrato incluye cada ejemplo JSON versionado');
  verifyAccess(examples, bundle);
  verifyMeasurements(examples, bundle.components.parameters);
  verifyLateRecord(examples);
  verifyWorkSessions(examples, bundle.paths);
  console.log(`${Object.keys(examples).length} ejemplos verificados. Las comprobaciones entre ejemplos son coherentes.`);
} finally {
  rmSync(bundlePath, { force: true });
  rmdirSync(output);
}
