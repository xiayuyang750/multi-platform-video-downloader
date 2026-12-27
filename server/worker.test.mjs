import { test } from 'node:test';
import assert from 'node:assert/strict';
import { createHmac, generateKeyPairSync, verify as cryptoVerify } from 'node:crypto';
import worker from './worker.js';

// 测试用 P-256 密钥对：私钥交给 Worker 签发，公钥用来校验签出的 v2 token
const testPair = generateKeyPairSync('ec', { namedCurve: 'P-256' });
const TEST_PRIVATE_PEM = testPair.privateKey.export({ type: 'pkcs8', format: 'pem' }).toString();

/** 内存版 KV，接口与 Cloudflare KV 保持一致（只实现用到的几个方法）。 */
function makeEnv() {
  const store = new Map();
  return {
    LICENSES: {
      async get(k) { return store.has(k) ? store.get(k) : null; },
      async put(k, v) { store.set(k, v); },
      async delete(k) { store.delete(k); },
      async list({ prefix = '', limit, cursor } = {}) {
        const all = [...store.keys()].filter((k) => k.startsWith(prefix)).sort();
        const start = cursor ? Number(cursor) : 0;
        const end = start + (limit || all.length);
        return {
          keys: all.slice(start, end).map((name) => ({ name })),
          list_complete: end >= all.length,
          cursor: String(end),
        };
      },
    },
    LICENSE_PRIVATE_KEY: TEST_PRIVATE_PEM,
    LICENSE_SECRET: 'test-secret',
    ADMIN_TOKEN: 'test-admin',
    __store: store,
  };
}

const BASE = 'https://license.test';

function call(env, path, { method = 'GET', body, headers = {} } = {}) {
  return worker.fetch(
    new Request(BASE + path, {
      method,
      headers: { 'content-type': 'application/json', ...headers },
      body: body === undefined ? undefined : JSON.stringify(body),
    }),
    env,
  );
}

async function json(res) {
  return { status: res.status, body: await res.json() };
}

async function newKey(env, count = 1) {
  const r = await call(env, '/admin/api/keys', {
    method: 'POST',
    headers: { authorization: 'Bearer test-admin' },
    body: { count },
  });
  const j = await r.json();
  return j.keys;
}

test('管理接口没有 token 时返回 401', async () => {
  const env = makeEnv();
  const { status } = await json(await call(env, '/admin/api/keys', { method: 'POST', body: {} }));
  assert.equal(status, 401);
});

test('生成密钥的格式是 WM-XXXX-XXXX-XXXX', async () => {
  const env = makeEnv();
  const keys = await newKey(env, 3);
  assert.equal(keys.length, 3);
  for (const k of keys) {
    assert.match(k, /^WM(-[0-9A-HJKMNP-TV-Z]{4}){3}$/);
  }
  assert.equal(new Set(keys).size, 3, '生成的密钥不能重复');
});

test('不存在的密钥激活失败', async () => {
  const env = makeEnv();
  const { status, body } = await json(
    await call(env, '/api/activate', { method: 'POST', body: { key: 'WM-0000-0000-0000', device: 'dev-a' } }),
  );
  assert.equal(status, 404);
  assert.equal(body.ok, false);
  assert.equal(body.code, 'invalid_key');
});

test('首次激活成功并返回 token', async () => {
  const env = makeEnv();
  const [key] = await newKey(env);
  const { status, body } = await json(
    await call(env, '/api/activate', { method: 'POST', body: { key, device: 'dev-a' } }),
  );
  assert.equal(status, 200);
  assert.equal(body.ok, true);
  const parts = String(body.token || '').split('.');
  assert.equal(parts.length, 3, 'v2 token 应该是 v2.payload.sig 三段');
  assert.equal(parts[0], 'v2');
  const sigOk = cryptoVerify(
    'sha256',
    Buffer.from(`v2.${parts[1]}`),
    { key: testPair.publicKey, dsaEncoding: 'ieee-p1363' },
    Buffer.from(parts[2], 'base64url'),
  );
  assert.ok(sigOk, 'token 必须能用对应公钥验签');
  assert.ok(body.exp > Date.now() / 1000, 'exp 必须是未来时间');
});

test('verify 能通过服务端 v2 签名 token 校验', async () => {
  const env = makeEnv();
  const [key] = await newKey(env);
  const act = await (await call(env, '/api/activate', { method: 'POST', body: { key, device: 'dev-a' } })).json();
  const good = await json(
    await call(env, '/api/verify', { method: 'POST', body: { key, device: 'dev-a', token: act.token } }),
  );
  assert.equal(good.body.ok, true);
  assert.equal(good.body.token, null, '不临近过期的 v2 token 不需要续签');
});

test('旧版 HMAC token 仍能校验，并换发 v2 token', async () => {
  const env = makeEnv();
  const [key] = await newKey(env);
  const exp = Math.floor(Date.now() / 1000) + 3600;
  const payload = b64url(JSON.stringify({ k: key, d: 'dev-a', e: exp }));
  const legacy = `${payload}.${await hmac(payload, env.LICENSE_SECRET)}`;
  const res = await json(
    await call(env, '/api/verify', { method: 'POST', body: { key, device: 'dev-a', token: legacy } }),
  );
  assert.equal(res.body.ok, true);
  assert.ok(String(res.body.token || '').startsWith('v2.'), '校验后必须换发 v2 token');
  const fresh = res.body.token.split('.');
  const sigOk = cryptoVerify(
    'sha256',
    Buffer.from(`v2.${fresh[1]}`),
    { key: testPair.publicKey, dsaEncoding: 'ieee-p1363' },
    Buffer.from(fresh[2], 'base64url'),
  );
  assert.ok(sigOk);
});

test('其它密钥签出的伪造 token 校验失败', async () => {
  const env = makeEnv();
  const [key] = await newKey(env);
  const other = generateKeyPairSync('ec', { namedCurve: 'P-256' });
  const payload = b64url(JSON.stringify({ k: key, d: 'dev-a', e: Math.floor(Date.now() / 1000) + 3600 }));
  const { createSign } = await import('node:crypto');
  const signer = createSign('sha256');
  signer.update(`v2.${payload}`);
  const sig = signer.sign({ key: other.privateKey, dsaEncoding: 'ieee-p1363' }).toString('base64url');
  const { body } = await json(
    await call(env, '/api/verify', { method: 'POST', body: { key, device: 'dev-a', token: `v2.${payload}.${sig}` } }),
  );
  assert.equal(body.ok, false);
  assert.equal(body.code, 'bad_token');
});

test('同一台设备重复激活仍然成功', async () => {
  const env = makeEnv();
  const [key] = await newKey(env);
  await call(env, '/api/activate', { method: 'POST', body: { key, device: 'dev-a' } });
  const { body } = await json(
    await call(env, '/api/activate', { method: 'POST', body: { key, device: 'dev-a' } }),
  );
  assert.equal(body.ok, true);
});

test('换一台设备激活被拒绝', async () => {
  const env = makeEnv();
  const [key] = await newKey(env);
  await call(env, '/api/activate', { method: 'POST', body: { key, device: 'dev-a' } });
  const { status, body } = await json(
    await call(env, '/api/activate', { method: 'POST', body: { key, device: 'dev-b' } }),
  );
  assert.equal(status, 409);
  assert.equal(body.code, 'bound_elsewhere');
  assert.equal(body.ok, false);
});

test('密钥大小写与多余空格会被归一化', async () => {
  const env = makeEnv();
  const [key] = await newKey(env);
  const messy = '  ' + key.toLowerCase().replace(/-/g, ' ') + '  ';
  const { body } = await json(
    await call(env, '/api/activate', { method: 'POST', body: { key: messy, device: 'dev-a' } }),
  );
  assert.equal(body.ok, true, '小写、空格、缺少横线都应能识别');
});

test('verify 校验 token 与设备绑定', async () => {
  const env = makeEnv();
  const [key] = await newKey(env);
  const act = await (await call(env, '/api/activate', { method: 'POST', body: { key, device: 'dev-a' } })).json();

  const good = await json(
    await call(env, '/api/verify', { method: 'POST', body: { key, device: 'dev-a', token: act.token } }),
  );
  assert.equal(good.body.ok, true);

  const otherDevice = await json(
    await call(env, '/api/verify', { method: 'POST', body: { key, device: 'dev-b', token: act.token } }),
  );
  assert.equal(otherDevice.body.ok, false);
  assert.equal(otherDevice.body.code, 'bound_elsewhere');
});

test('被篡改的 token 校验失败', async () => {
  const env = makeEnv();
  const [key] = await newKey(env);
  const act = await (await call(env, '/api/activate', { method: 'POST', body: { key, device: 'dev-a' } })).json();
  const tampered = act.token.slice(0, -2) + (act.token.endsWith('aa') ? 'bb' : 'aa');
  const { body } = await json(
    await call(env, '/api/verify', { method: 'POST', body: { key, device: 'dev-a', token: tampered } }),
  );
  assert.equal(body.ok, false);
  assert.equal(body.code, 'bad_token');
});

test('过期 token 校验失败', async () => {
  const env = makeEnv();
  const [key] = await newKey(env);
  await call(env, '/api/activate', { method: 'POST', body: { key, device: 'dev-a' } });

  // 用与服务端相同的算法伪造一个已过期的 token，验证过期判定确实生效
  const payload = b64url(JSON.stringify({ k: key, d: 'dev-a', e: Math.floor(Date.now() / 1000) - 10 }));
  const sig = await hmac(payload, env.LICENSE_SECRET);
  const { body } = await json(
    await call(env, '/api/verify', { method: 'POST', body: { key, device: 'dev-a', token: `${payload}.${sig}` } }),
  );
  assert.equal(body.ok, false);
  assert.equal(body.code, 'token_expired');
});

test('封禁后激活与校验都失败', async () => {
  const env = makeEnv();
  const [key] = await newKey(env);
  const act = await (await call(env, '/api/activate', { method: 'POST', body: { key, device: 'dev-a' } })).json();

  await call(env, '/admin/api/revoke', {
    method: 'POST',
    headers: { authorization: 'Bearer test-admin' },
    body: { key, banned: true },
  });

  const again = await json(await call(env, '/api/activate', { method: 'POST', body: { key, device: 'dev-a' } }));
  assert.equal(again.body.ok, false);
  assert.equal(again.body.code, 'revoked');

  const verify = await json(
    await call(env, '/api/verify', { method: 'POST', body: { key, device: 'dev-a', token: act.token } }),
  );
  assert.equal(verify.body.ok, false);
  assert.equal(verify.body.code, 'revoked');
});

test('缺少参数返回 400', async () => {
  const env = makeEnv();
  const { status, body } = await json(await call(env, '/api/activate', { method: 'POST', body: { key: '' } }));
  assert.equal(status, 400);
  assert.equal(body.code, 'bad_request');
});

test('管理列表能看到密钥的绑定设备', async () => {
  const env = makeEnv();
  const [key] = await newKey(env);
  await call(env, '/api/activate', { method: 'POST', body: { key, device: 'dev-a' } });
  const { body } = await json(
    await call(env, '/admin/api/keys', { headers: { authorization: 'Bearer test-admin' } }),
  );
  assert.equal(body.ok, true);
  const item = body.items.find((it) => it.key === key);
  assert.ok(item, '列表里必须有刚生成的密钥');
  assert.equal(item.device, 'dev-a');
  assert.equal(item.banned, false);
});

test('列表接口按 limit / cursor 分页', async () => {
  const env = makeEnv();
  await newKey(env, 3);
  const headers = { authorization: 'Bearer test-admin' };

  const first = await json(await call(env, '/admin/api/keys?limit=2', { headers }));
  assert.equal(first.body.ok, true);
  assert.equal(first.body.items.length, 2);
  assert.equal(first.body.complete, false);
  assert.ok(first.body.cursor, '未取完时必须给出游标');

  const second = await json(
    await call(env, `/admin/api/keys?limit=2&cursor=${encodeURIComponent(first.body.cursor)}`, { headers }),
  );
  assert.equal(second.body.items.length, 1);
  assert.equal(second.body.complete, true);
  assert.equal(second.body.cursor, '');
});

test('单次生成数量最多 20 个', async () => {
  const env = makeEnv();
  const keys = await newKey(env, 999);
  assert.equal(keys.length, 20);
});

test('管理接口不返回 CORS 头，公开接口保留', async () => {
  const env = makeEnv();
  const admin = await call(env, '/admin/api/keys', { headers: { authorization: 'Bearer test-admin' } });
  assert.equal(admin.headers.get('access-control-allow-origin'), null);
  const health = await call(env, '/api/health');
  assert.equal(health.headers.get('access-control-allow-origin'), '*');
});

test('管理页带安全响应头', async () => {
  const env = makeEnv();
  const res = await call(env, '/admin');
  const csp = res.headers.get('content-security-policy') || '';
  assert.match(csp, /default-src 'none'/);
  assert.equal(res.headers.get('x-content-type-options'), 'nosniff');
  assert.equal(res.headers.get('cache-control'), 'no-store');
});

test('管理操作会写入审计日志', async () => {
  const env = makeEnv();
  const headers = { authorization: 'Bearer test-admin' };
  const [key] = await newKey(env, 2);
  await call(env, '/admin/api/revoke', { method: 'POST', headers, body: { key, banned: true } });

  const { body } = await json(await call(env, '/admin/api/logs', { headers }));
  assert.equal(body.ok, true);
  assert.equal(body.items[0].action, 'revoke');
  assert.equal(body.items[0].key, key);
  assert.equal(body.items[1].action, 'create');
  assert.equal(body.items[1].count, 2);
});

test('管理口令连续失败会被限流', async () => {
  const env = makeEnv();
  const ip = '203.0.113.77';
  const bad = { authorization: 'Bearer wrong', 'cf-connecting-ip': ip };
  let last;
  for (let i = 0; i < 8; i++) {
    last = await json(await call(env, '/admin/api/keys', { headers: bad }));
    assert.equal(last.status, 401);
  }
  const blocked = await json(await call(env, '/admin/api/keys', { headers: bad }));
  assert.equal(blocked.status, 429);
  assert.equal(blocked.body.code, 'too_many_attempts');
});

test('激活时上报的设备信息会按白名单落库', async () => {
  const env = makeEnv();
  const [key] = await newKey(env);
  await call(env, '/api/activate', {
    method: 'POST',
    body: {
      key,
      device: 'dev-a',
      info: {
        manufacturer: 'Xiaomi',
        brand: 'Redmi',
        model: '23127PN0CC',
        android: '15',
        sdk: 35,
        app: '1.0.7',
        evil: 'x',
      },
    },
  });

  const { body } = await json(
    await call(env, '/admin/api/keys', { headers: { authorization: 'Bearer test-admin' } }),
  );
  const item = body.items.find((it) => it.key === key);
  assert.equal(item.info.brand, 'Redmi');
  assert.equal(item.info.model, '23127PN0CC');
  assert.equal(item.info.sdk, '35');
  assert.equal(item.info.evil, undefined, '白名单之外的字段不能落库');
});

test('旧客户端先绑定，新版校验可补全设备信息', async () => {
  const env = makeEnv();
  const [key] = await newKey(env);
  const act = await (
    await call(env, '/api/activate', { method: 'POST', body: { key, device: 'dev-a' } })
  ).json();
  assert.equal(act.ok, true);

  await call(env, '/api/verify', {
    method: 'POST',
    body: { key, device: 'dev-a', token: act.token, info: { brand: 'Redmi', model: '23127PN0CC' } },
  });

  const { body } = await json(
    await call(env, '/admin/api/keys', { headers: { authorization: 'Bearer test-admin' } }),
  );
  assert.equal(body.items.find((it) => it.key === key).info.model, '23127PN0CC');
});

test('设备信息格式不对不影响激活', async () => {
  const env = makeEnv();
  const [key] = await newKey(env);
  const { body } = await json(
    await call(env, '/api/activate', {
      method: 'POST',
      body: { key, device: 'dev-a', info: { model: { nested: true }, brand: 123 } },
    }),
  );
  assert.equal(body.ok, true);
  assert.equal(body.code, undefined);
});

test('备注可以修改并写入审计日志', async () => {
  const env = makeEnv();
  const headers = { authorization: 'Bearer test-admin' };
  const [key] = await newKey(env);

  const { body } = await json(
    await call(env, '/admin/api/note', { method: 'POST', headers, body: { key, note: '  售后跟进  ' } }),
  );
  assert.equal(body.ok, true);
  assert.equal(body.note, '售后跟进');

  const list = await json(await call(env, '/admin/api/keys', { headers }));
  assert.equal(list.body.items.find((it) => it.key === key).note, '售后跟进');

  const logs = await json(await call(env, '/admin/api/logs', { headers }));
  assert.equal(logs.body.items[0].action, 'note');
  assert.equal(logs.body.items[0].key, key);
});

test('未知路径返回 404', async () => {
  const env = makeEnv();
  const { status } = await json(await call(env, '/nope'));
  assert.equal(status, 404);
});

// ---- 删除密钥（仅未绑定 / 已解绑可删） ----

test('已绑定设备的密钥拒绝删除，解绑后可以删除', async () => {
  const env = makeEnv();
  const headers = { authorization: 'Bearer test-admin' };
  const [key] = await newKey(env);
  await call(env, '/api/activate', { method: 'POST', body: { key, device: 'dev-a' } });

  const denied = await json(await call(env, '/admin/api/delete', { method: 'POST', headers, body: { key } }));
  assert.equal(denied.status, 409);
  assert.equal(denied.body.ok, false);
  assert.equal(denied.body.code, 'still_bound');
  assert.equal(await env.LICENSES.get('key:' + key) !== null, true, '被拒绝时记录必须还在');

  await call(env, '/admin/api/unbind', { method: 'POST', headers, body: { key } });
  const deleted = await json(await call(env, '/admin/api/delete', { method: 'POST', headers, body: { key } }));
  assert.equal(deleted.status, 200);
  assert.equal(deleted.body.ok, true);
  assert.equal(await env.LICENSES.get('key:' + key), null, '删除后 KV 记录必须移除');

  const list = await json(await call(env, '/admin/api/keys', { headers }));
  assert.equal(list.body.items.find((it) => it.key === key), undefined);
  const again = await json(await call(env, '/api/activate', { method: 'POST', body: { key, device: 'dev-a' } }));
  assert.equal(again.body.code, 'invalid_key');
});

test('未绑定的密钥可以直接删除，并写入审计日志', async () => {
  const env = makeEnv();
  const headers = { authorization: 'Bearer test-admin' };
  const [key] = await newKey(env);

  const deleted = await json(await call(env, '/admin/api/delete', { method: 'POST', headers, body: { key } }));
  assert.equal(deleted.status, 200);
  assert.equal(deleted.body.ok, true);
  assert.equal(await env.LICENSES.get('key:' + key), null);

  const logs = await json(await call(env, '/admin/api/logs', { headers }));
  assert.equal(logs.body.items[0].action, 'delete');
  assert.equal(logs.body.items[0].key, key);
});

test('删除不存在的密钥返回 404，格式不对返回 400', async () => {
  const env = makeEnv();
  const headers = { authorization: 'Bearer test-admin' };
  const missing = await json(
    await call(env, '/admin/api/delete', { method: 'POST', headers, body: { key: 'WM-0000-0000-0000' } }),
  );
  assert.equal(missing.status, 404);
  assert.equal(missing.body.code, 'invalid_key');

  const bad = await json(await call(env, '/admin/api/delete', { method: 'POST', headers, body: { key: 'nope' } }));
  assert.equal(bad.status, 400);
  assert.equal(bad.body.code, 'bad_request');
});

// ---- 设备信息上行 / 更新 ----

test('设备升级系统或 App 后，联网校验会同步更新版本信息', async () => {
  const env = makeEnv();
  const headers = { authorization: 'Bearer test-admin' };
  const [key] = await newKey(env);

  const act = await (
    await call(env, '/api/activate', {
      method: 'POST',
      body: {
        key,
        device: 'dev-a',
        info: { brand: 'Redmi', model: '23127PN0CC', android: '15', sdk: 35, app: '2.2.2' },
      },
    })
  ).json();
  assert.equal(act.ok, true);

  const first = await json(await call(env, '/admin/api/keys', { headers }));
  const before = first.body.items.find((it) => it.key === key);
  assert.equal(before.info.android, '15');
  assert.equal(before.info.app, '2.2.2');
  assert.ok(before.infoAt > 0, '首次激活上报设备信息时应写入 infoAt');

  const verify = await json(
    await call(env, '/api/verify', {
      method: 'POST',
      body: {
        key,
        device: 'dev-a',
        token: act.token,
        info: { brand: 'Redmi', model: '23127PN0CC', android: '16', sdk: 36, app: '2.3.0' },
      },
    }),
  );
  assert.equal(verify.body.ok, true);

  const second = await json(await call(env, '/admin/api/keys', { headers }));
  const after = second.body.items.find((it) => it.key === key);
  assert.equal(after.info.android, '16');
  assert.equal(after.info.sdk, '36');
  assert.equal(after.info.app, '2.3.0');
  assert.equal(after.info.brand, 'Redmi');
  assert.equal(after.info.model, '23127PN0CC');
  assert.ok(after.infoAt >= before.infoAt);
});

// ---- 测试辅助：与服务端一致的 base64url / HMAC ----

function b64url(s) {
  return Buffer.from(s, 'utf8').toString('base64').replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
}

async function hmac(payload, secret) {
  const { createHmac } = await import('node:crypto');
  return createHmac('sha256', secret).update(payload).digest('base64')
    .replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
}
