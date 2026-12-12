import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { authorize, verifyGrant } from './verify-grant.mjs';

const vector = JSON.parse(readFileSync(new URL('./grant-test-vectors.json', import.meta.url), 'utf8'));
const before = vector.expiresAtEpochSeconds - 60;
const asset = '33333333-3333-3333-3333-333333333333';
const path = (file = 'index.m3u8', quality = 'standard', recording = vector.recordingId) =>
  `/g/${vector.token}/recordings/${recording}/${asset}/${quality}/${file}`;

test('accepts the backend-issued vector token before expiry', async () => {
  const claims = await verifyGrant(vector.token, vector.secret, before);
  assert.deepEqual(claims, { sessionId: vector.sessionId, recordingId: vector.recordingId, quality: vector.quality, expiresAt: vector.expiresAtEpochSeconds });
});

test('rejects expired, forged and wrong-secret tokens', async () => {
  assert.equal(await verifyGrant(vector.token, vector.secret, vector.expiresAtEpochSeconds), null);
  const [v, payload, sig] = vector.token.split('.');
  // Forgery: upgrade the quality claim while reusing the original signature.
  const upgraded = Buffer.from(Buffer.from(payload, 'base64url').toString().replace('|STANDARD|', '|HIGH|')).toString('base64url');
  assert.equal(await verifyGrant(`${v}.${upgraded}.${sig}`, vector.secret, before), null);
  assert.equal(await verifyGrant(vector.token, 'some-other-secret-0123456789abcdef', before), null);
  assert.equal(await verifyGrant('v2.' + payload + '.' + sig, vector.secret, before), null);
});

test('authorizes manifest and segments for the granted recording and quality only', async () => {
  assert.deepEqual(await authorize(path(), vector.secret, before), { ok: true, originPath: `recordings/${vector.recordingId}/${asset}/standard/index.m3u8` });
  assert.equal((await authorize(path('seg_00003.ts'), vector.secret, before)).ok, true);
  assert.equal((await authorize(path('index.m3u8', 'high'), vector.secret, before)).status, 403);
  assert.equal((await authorize(path('index.m3u8', 'standard', '44444444-4444-4444-4444-444444444444'), vector.secret, before)).status, 403);
});

test('rejects traversal and unexpected files', async () => {
  assert.equal((await authorize(path('../../masters/x.wav'), vector.secret, before)).status, 403);
  assert.equal((await authorize(`/g/${vector.token}/recordings/${vector.recordingId}/${asset}/standard/../../../etc/passwd`, vector.secret, before)).status, 403);
  assert.equal((await authorize(path('secret.wav'), vector.secret, before)).status, 403);
  assert.equal((await authorize('/recordings/x/index.m3u8', vector.secret, before)).status, 404);
});

test('serves only exact public artwork derivatives without a grant', async () => {
  const art = `/artwork/${vector.recordingId}/${asset}/640.jpg`;
  assert.deepEqual(await authorize(art, vector.secret, before), { ok: true, originPath: art.slice(1) });
  assert.equal((await authorize(`/artwork/${vector.recordingId}/${asset}/9999.jpg`, vector.secret, before)).status, 404);
  assert.equal((await authorize(`/artwork/${vector.recordingId}/../masters/x.wav`, vector.secret, before)).status, 404);
  assert.equal((await authorize(`/recordings/${vector.recordingId}/${asset}/standard/index.m3u8`, vector.secret, before)).status, 404);
});
