#!/usr/bin/env python3
"""Answers the open questions of the import report of the sample shop (the hub's conformance/fixtures/sample-shop), the way its owner would.

Usage: answer.py import/<Module>.import.json, with SHOWN_KEY=no to leave the keys on the server (search.mjs reads it too).
"""
import json
import os
import sys

CODES = {"new": "New", "paid": "Paid", "shipped": "Shipped", "P": "Person", "C": "Company"}

path = sys.argv[1]
with open(path, encoding="utf-8") as file:
    report = json.load(file)

for question in report["compatibility"]:
    question["answer"] = question.get("answer") or "safe"

for table in report["tables"]:
    for column in table["columns"]:
        if column.get("timestamp"):
            column["timestamp"]["confirmed"] = True
        for code in column.get("codes") or []:
            code["name"] = CODES[code["value"]]
        required = column.get("required")
        if required and not required.get("answer") and column["use"] != "key":
            # As the sample shop's README says: a price level is always 1 and not shown, the day of registration is the day of the create, the rest comes with the request.
            if column["column"] == "price_level":
                column["use"] = "skip"
                required["answer"], required["value"] = "fixed", "1"
            elif column["column"] == "registered_on":
                column["use"] = "readOnly"
                required["answer"] = "timeOfCreate"
            elif column["use"] in ("field", "reference"):
                required["answer"] = "request"
            else:
                # A required column of a kind that no request can set, such as one of the products' added_on.
                required["answer"] = "timeOfCreate" if "date" in column["databaseType"] or "time" in column["databaseType"] else "fixed"
                if required["answer"] == "fixed":
                    required["value"] = "1"

# People know an order by its number, which is the key (hub ADR 0018, decision 21).
for table in report["tables"]:
    asked = (table.get("key") or {}).get("shown")
    if asked:
        asked["answer"] = "no" if os.environ.get("SHOWN_KEY") == "no" else "yes"

# A party's customer and supplier are records over the root, their own part and the person or company part that "kind" chooses.
if report["module"] == "Shop":
    for entity in report["entities"]:
        if entity["name"] in ("PartyCustomer", "PartySupplier"):
            entity["optionalParts"] = [
                {"table": "party_persons", "chosenBy": "kind", "value": "P"},
                {"table": "party_companies", "chosenBy": "kind", "value": "C"},
            ]
    report["entities"] = [e for e in report["entities"] if e["name"] not in ("PartyPerson", "PartyCompany")]

# A filter and an order by a time that the database keeps without a zone, so that the code for it is compiled and run.
for entity in report["entities"]:
    if entity["name"] == "Order":
        entity["filterBy"] = sorted(set((entity.get("filterBy") or []) + ["orderedAt"]))
        entity["sortBy"] = sorted(set((entity.get("sortBy") or []) + ["orderedAt"]))

# An order by a column that may be empty and lies on a part that may be missing, so that the code for it is compiled and run.
columns = {(t["table"].split(".")[-1], c["column"]): c for t in report["tables"] for c in t["columns"]}
birth = columns.get(("party_persons", "birth_date"), {}).get("property")
if report["module"] == "Shop" and not birth:
    sys.exit("The report has no property for party_persons.birth_date: the sort by a column that may be empty would go untested.")
for entity in report["entities"]:
    if entity["name"] in ("PartyCustomer", "PartySupplier") and birth:
        entity["sortBy"] = sorted(set((entity.get("sortBy") or []) + [birth]))

# Writing is switched on where the conformance fixtures write; everything else stays read-only.
WRITTEN = {"Product", "PartyCustomer", "PartySupplier"}
for entity in report["entities"]:
    if entity["name"] in WRITTEN:
        entity["writing"] = {"enabled": True, "otherApplicationKeepsOtherDataUpToDate": "no", "otherApplicationStoppedWriting": "no"}

with open(path, "w", encoding="utf-8") as file:
    json.dump(report, file, indent=2)
