Copied from eolent/eolent-dotnet at commit 2aa74e9141c4cd3acd01b091667fa82941457abb:

- sample-shop.postgresql.sql and DjangoShape.postgresql.sql are tests/Shared/DbImport/ of that commit, unchanged.
- *.import.json and *.import.md are what `eolent db import` of that commit wrote on PostgreSQL 18 for those scripts
  (shop, django), with --describe ../describe.json (described), after `--module Catalog --tables categories,products`
  (catalog, earlier), over ../answered.input.json (answered) for the sample shop with ../labels.postgresql.sql (asked, and declared over ../declared.input.json)
  and for ../edge.postgresql.sql, schema "Odd Schema" (edge).

- *.adopt.sql and *.rollback.sql are the scripts it wrote for shop, django and edge.

The Kotlin command writes the same files, but for the server's version and the sizes. To move to a later commit, copy the
scripts again and run that commit's command on the same databases.

`enforced` on references (and its remark in declared.import.md) is what commit 535b1e38 (branch
feat/db-import-generate-read) writes for the same databases; that branch is otherwise behind the commit above.

`fromDefault` on keys is what the write branch of that repository (feat/db-import-generate-write) writes.
