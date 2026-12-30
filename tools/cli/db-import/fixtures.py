#!/usr/bin/env python3
"""Writes the fixtures of the hub's bound-tenant, imported-entities and imported-records categories for the application of
check-db-import.sh, from the hub's example-shop.json.

Usage: fixtures.py <hub>/conformance/fixtures/example-shop.json <tenant A id> <tenant B id> <postgresql|mysql> <out file> <schema>
"""
import json
import re
import sys

source, tenant_a, tenant_b, database, target, schema = sys.argv[1:]
with open(source, encoding="utf-8") as file:
    example = json.load(file)

# Only what the three categories use: the application is the import and nothing else.
keep = ("$schema", "fixturesVersion", "importedModule", "importedRecords")
fixtures = {key: value for key, value in example.items() if key in keep}
fixtures["tenants"] = {"a": {"id": tenant_a, "slug": "alpha"}, "b": {"id": tenant_b, "slug": "beta"}}
fixtures["principals"] = {"tenantA": {"tokenEnv": "EOLENT_TOKEN_TENANT_A"}, "tenantB": {"tokenEnv": "EOLENT_TOKEN_TENANT_B"}}
fixtures["resource"] = example["resource"]
fixtures["deployment"] = {"tenancy": "multi", "capabilities": ["concurrency", "audit", "importedRecords"]}

# The other application's tables have no referrer of their own here (a tenant-scoped module that refers to an imported
# entity is not part of the import).
fixtures["importedModule"].pop("referrer", None)
fixtures["importedModule"]["createPermission"] = "Shop.Products.Create"


def own(value):
    """The statements of the hub are PostgreSQL's with the shop in the schema shop. MySQL's sample has no schema, and keeps a
    UUID as 16 bytes; on PostgreSQL the check may have the shop in another schema."""
    if isinstance(value, dict):
        return {key: own(item) for key, item in value.items()}
    if isinstance(value, list):
        return [own(item) for item in value]
    if isinstance(value, str) and re.match(r"(SELECT|INSERT|UPDATE|DELETE) ", value):
        if database == "mysql":
            return value.replace("shop.", "").replace("eolent_id = '{id}'", "eolent_id = UUID_TO_BIN('{id}')")
        return value.replace("shop.", schema + ".")
    return value


fixtures["importedModule"] = own(fixtures["importedModule"])
fixtures["importedRecords"] = own(fixtures["importedRecords"])

with open(target, "w", encoding="utf-8") as file:
    json.dump(fixtures, file, indent=2)
