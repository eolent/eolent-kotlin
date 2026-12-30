#!/usr/bin/env python3
"""Writes the fixtures of the hub's bound-tenant, imported-entities and imported-records categories for the application of
check-db-import.sh, from the hub's example-shop.json.

Usage: fixtures.py <hub>/conformance/fixtures/example-shop.json <tenant A id> <tenant B id> <postgresql|mysql> <out file>
"""
import json
import re
import sys

source, tenant_a, tenant_b, database, target = sys.argv[1:]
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


def mysql(value):
    """The statements of the hub are PostgreSQL's: MySQL's sample has no schema, and keeps a UUID as 16 bytes."""
    if isinstance(value, dict):
        return {key: mysql(item) for key, item in value.items()}
    if isinstance(value, list):
        return [mysql(item) for item in value]
    if isinstance(value, str) and re.match(r"(SELECT|INSERT|UPDATE|DELETE) ", value):
        return value.replace("shop.", "").replace("eolent_id = '{id}'", "eolent_id = UUID_TO_BIN('{id}')")
    return value


if database == "mysql":
    fixtures["importedModule"] = mysql(fixtures["importedModule"])
    fixtures["importedRecords"] = mysql(fixtures["importedRecords"])

with open(target, "w", encoding="utf-8") as file:
    json.dump(fixtures, file, indent=2)
