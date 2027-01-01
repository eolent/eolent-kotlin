// What the hub's categories do not ask about q of an imported list, against the application of check-db-import.sh. An order
// has no text field:
//   - where its key is shown as a number (hub ADR 0018, decision 21), q is that number and never a part of one, and the list
//     is sorted and filtered by it,
//   - else q is the short id, as the order's picker asks (SHOWN_KEY=no, as answer.py reads it).
// Usage: node search.mjs, with EOLENT_BASE_URL and EOLENT_TOKEN_TENANT_A.
import assert from 'node:assert/strict';

const shown = process.env.SHOWN_KEY !== 'no';

async function items(query) {
  const response = await fetch(`${process.env.EOLENT_BASE_URL}/api/v1/orders?${query}`, {
    headers: { Authorization: `Bearer ${process.env.EOLENT_TOKEN_TENANT_A}` },
  });
  const text = await response.text();
  assert.equal(response.status, 200, `${query}: ${text}`);
  return JSON.parse(text).items;
}

const ids = async (query) => (await items(query)).map((item) => item.id);
const orders = await items('limit=100');
const order = orders[0];
const short = order.id.slice(-8);

if (shown) {
  const numbers = orders.map((item) => item.number);
  // The key has 64 bits, so the number is a string of its digits; the list is still sorted as numbers.
  assert.ok(numbers.length > 1 && numbers.every((number) => typeof number === 'string' && /^(0|-?[1-9][0-9]*)$/.test(number)), JSON.stringify(numbers));
  assert.deepEqual(await ids(`q=${order.number}`), [order.id]);
  assert.deepEqual(await ids(`q=${order.number}0`), []);
  assert.deepEqual(await ids(`q=${short}`), []);
  // Only as it is written.
  assert.deepEqual(await ids(`q=00${order.number}`), []);
  assert.deepEqual(await ids(`q=%2B${order.number}`), []);
  assert.deepEqual(await ids(`filter[number]=${order.number}`), [order.id]);
  const down = (await items('sort=-number&limit=100')).map((item) => item.number);
  assert.deepEqual(down, [...numbers].sort((first, second) => Number(BigInt(second) > BigInt(first)) - Number(BigInt(second) < BigInt(first))));
  // The API's description gives the pattern of the string.
  const description = await (await fetch(`${process.env.EOLENT_BASE_URL}/openapi/v1.json`, {
    headers: { Authorization: `Bearer ${process.env.EOLENT_TOKEN_TENANT_A}` },
  })).json();
  const patterns = Object.values(description.components.schemas).map((schema) => schema.properties?.number?.pattern);
  assert.ok(patterns.includes('^(0|-?[1-9][0-9]*)$'), JSON.stringify(patterns));
  console.log('search: an order is found by its number, and the list is sorted and filtered by it');
} else {
  assert.ok(orders.every((item) => !('number' in item)), 'the key is not shown');
  for (const [asked, found] of [[short, [order.id]], [order.id.slice(-6).toUpperCase(), [order.id]], ['zzzz', []], [order.id.slice(-3), []]]) {
    assert.deepEqual(await ids(`q=${asked}`), found, asked);
  }
  console.log('search: an entity without a text field is found by its short id');
}
