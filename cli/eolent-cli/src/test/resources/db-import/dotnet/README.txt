Copied from eolent/eolent-dotnet at commit e1505c0c2bb5094aa1e020c05ca375a5c194647e:

- sample-shop.postgresql.sql and DjangoShape.postgresql.sql are tests/Shared/DbImport/ of that commit, unchanged.
- *.import.json and *.import.md are what `eolent db import` of that commit wrote on PostgreSQL 18 for those scripts
  (shop, django), with --describe ../describe.json (described), after `--module Catalog --tables categories,products`
  (catalog, earlier), over ../answered.input.json (answered) and for ../edge.postgresql.sql, schema "Odd Schema" (edge).

The Kotlin command writes the same files, but for the server's version and the sizes. To move to a later commit, copy the
scripts again and run that commit's command on the same databases.
