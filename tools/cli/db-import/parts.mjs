// A record whose required part is missing, against the application of check-db-import.sh: the list does not show it and the total does not count
// it, also with a search of the display field, which here is a column of the part (parts.sql).
// Usage: node parts.mjs, with EOLENT_BASE_URL and EOLENT_TOKEN_TENANT_A.
import assert from 'node:assert/strict';

async function list(query) {
  const response = await fetch(`${process.env.EOLENT_BASE_URL}/api/v1/member-cards?${query}`, {
    headers: { Authorization: `Bearer ${process.env.EOLENT_TOKEN_TENANT_A}` },
  });
  const text = await response.text();
  assert.equal(response.status, 200, text);
  return JSON.parse(text);
}

const all = await list('limit=100&includeTotal=true');
assert.equal(all.items.length, 2, JSON.stringify(all));
assert.equal(all.totalCount, all.items.length, JSON.stringify(all));
const found = await list('q=gold&includeTotal=true');
assert.deepEqual(found.items.map((item) => item.label), ['Gold card']);
assert.equal(found.totalCount, 1, JSON.stringify(found));
console.log('parts: the total counts the listed records, and a search of a part answers with one');
