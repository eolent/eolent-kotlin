Copied from eolent/eolent-dotnet at commit 04537501ca7075a7b4601ffaff3054dc1c83ca48:

- sample-shop.postgresql.sql and DjangoShape.postgresql.sql are tests/Shared/DbImport/ of that commit, unchanged.
- *.import.json and *.import.md are what `eolent db import` of that commit wrote on PostgreSQL 18 for those scripts
  (shop, django), with --describe ../describe.json (described), after `--module Catalog --tables categories,products`
  (catalog, earlier), over ../answered.input.json (answered) and for ../edge.postgresql.sql, schema "Odd Schema" (edge).

The Kotlin command writes the same files, but for the server's version and the sizes. To move to a later commit, copy the
scripts again and run that commit's command on the same databases.
