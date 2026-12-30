// What the hub's categories do not ask, against the application of check-db-import.sh:
//   - two writers of one record at once: one is told 412 and nothing of the other's change is lost,
//   - a trigger of the other application that refuses answers 409 and writes nothing, and its message stays out of sight,
//   - a trigger that gives the key of a new row itself (identity or AUTO_INCREMENT): the key is read back,
//   - an entity without a text field is searched by its short id, as its picker asks.
// Usage: node writes.mjs <postgresql|mysql> <the schema of the shop's tables on PostgreSQL>, with EOLENT_BASE_URL, EOLENT_TOKEN_TENANT_A and EOLENT_SQL_COMMAND.
import { spawn } from 'node:child_process';
import assert from 'node:assert/strict';

const [database, owned] = process.argv.slice(2);
const mysql = database === 'mysql';
const shop = mysql ? '' : `${owned}.`;
const base = process.env.EOLENT_BASE_URL;

function sql(statements) {
  return new Promise((resolve, reject) => {
    const [command, ...args] = process.env.EOLENT_SQL_COMMAND.split(' ');
    const child = spawn(command, args, { stdio: ['pipe', 'pipe', 'inherit'] });
    let out = '';
    child.stdout.on('data', (data) => (out += data));
    child.on('close', (code) => (code === 0 ? resolve(out.trim()) : reject(new Error(`the statement failed: ${statements}`))));
    child.stdin.end(statements);
  });
}

async function call(method, path, body, headers = {}) {
  const response = await fetch(base + path, {
    method,
    headers: {
      Authorization: `Bearer ${process.env.EOLENT_TOKEN_TENANT_A}`,
      'Content-Type': method === 'PATCH' ? 'application/merge-patch+json' : 'application/json',
      ...headers,
    },
    body: body && JSON.stringify(body),
  });
  const text = await response.text();
  return { status: response.status, etag: response.headers.get('etag'), body: text ? JSON.parse(text) : null, text };
}

const pause = (ms) => new Promise((resolve) => setTimeout(resolve, ms));
const category = (await call('GET', '/api/v1/categories?limit=1')).body.items[0].id;
const product = (sku, name) => ({ sku, name, price: 2.5, categoryId: category });
const count = () => sql(`SELECT COUNT(*) FROM ${shop}products;`);

// Two writers. The row is held by another transaction, so that both requests are under way before either can read it.
for (let round = 1; round <= 3; round++) {
  const created = await call('POST', '/api/v1/products', product(`TWO-${round}`, `Two writers ${round}`));
  assert.equal(created.status, 201, created.text);
  const path = `/api/v1/products/${created.body.id}`;
  const { etag } = await call('GET', path);
  const id = mysql ? `UUID_TO_BIN('${created.body.id}')` : `'${created.body.id}'`;
  const held = sql(
    `BEGIN; SELECT product_id FROM ${shop}products WHERE eolent_id = ${id} FOR UPDATE; ` +
      `SELECT ${mysql ? 'SLEEP(4)' : 'pg_sleep(4)'}; COMMIT;`,
  );
  await pause(1000);
  const [first, second] = await Promise.all([
    call('PATCH', path, { name: `first ${round}` }, { 'If-Match': etag }),
    call('PATCH', path, { price: 9.75 }, { 'If-Match': etag }),
  ]);
  await held;
  assert.deepEqual([first.status, second.status].sort(), [200, 412], `${first.text}\n${second.text}`);
  const after = (await call('GET', path)).body;
  const winner = first.status === 200 ? { name: `first ${round}`, price: 2.5 } : { name: `Two writers ${round}`, price: 9.75 };
  assert.deepEqual({ name: after.name, price: after.price }, winner);
}
console.log('two writers: one change and one 412 in each of 3 rounds, nothing lost');

// A trigger that refuses, and one that gives the key of a new row itself.
const trigger = mysql
  ? [
      `CREATE TRIGGER products_rules BEFORE INSERT ON products FOR EACH ROW BEGIN ` +
        `IF NEW.name LIKE 'refuse%' THEN SET @m = CONCAT('no such name: ', NEW.name); SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = @m; END IF; ` +
        `IF NEW.name LIKE 'ownkey%' THEN SET NEW.product_id = 100000; END IF; ` +
        `IF NEW.name LIKE 'lowkey%' THEN SET NEW.product_id = 5000; END IF; END`,
      'DROP TRIGGER products_rules;',
    ]
  : [
      `CREATE FUNCTION ${shop}products_rules() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN ` +
        `IF NEW.name LIKE 'refuse%' THEN RAISE EXCEPTION 'no such name: %', NEW.name; END IF; ` +
        `IF NEW.name LIKE 'ownkey%' THEN NEW.product_id := 100000; END IF; ` +
        `IF NEW.name LIKE 'lowkey%' THEN NEW.product_id := 5000; END IF; RETURN NEW; END $$; ` +
        `CREATE TRIGGER products_rules BEFORE INSERT ON ${shop}products FOR EACH ROW EXECUTE FUNCTION ${shop}products_rules();`,
      `DROP TRIGGER products_rules ON ${shop}products;`,
    ];
await sql(mysql ? `DELIMITER //\n${trigger[0]} //\n` : trigger[0]);
try {
  const before = await count();
  const refused = await call('POST', '/api/v1/products', product('TRG-1', 'refuse-me-42'));
  assert.equal(refused.status, 409, refused.text);
  assert.equal(refused.body.code, 'Eolent.RefusedByDatabase');
  assert.ok(!refused.text.includes('refuse-me-42'), refused.text);
  assert.equal(await count(), before);
  // Both databases tell the key of the new row, also one that the trigger chose, above or below the counter.
  for (const [sku, name, key] of [['TRG-2', 'ownkey-1', '100000'], ['TRG-3', 'lowkey-1', '5000']]) {
    const own = await call('POST', '/api/v1/products', product(sku, name));
    assert.equal(own.status, 201, own.text);
    assert.equal(own.body.name, name);
    assert.equal(await sql(`SELECT product_id FROM ${shop}products WHERE sku = '${sku}';`), key);
  }
  console.log('triggers: a refusal is 409; a key given by the trigger is read back');
} finally {
  await sql(trigger[1]);
}

// An order has no text field: a record is named by the last eight digits of its id.
const order = (await call('GET', '/api/v1/orders?limit=1')).body.items[0].id;
for (const [asked, found] of [[order.slice(-8), [order]], [order.slice(-6).toUpperCase(), [order]], ['zzzz', []], [order.slice(-3), []]]) {
  const answer = await call('GET', `/api/v1/orders?q=${asked}`);
  assert.equal(answer.status, 200, answer.text);
  assert.deepEqual(answer.body.items.map((item) => item.id), found, asked);
}
console.log('search: an entity without a text field is found by its short id');
