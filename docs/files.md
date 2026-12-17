# Files on a record

A record of a module can have files: a contract its PDF, an order the e-mail it came from. The files module (`eolent-files`, hub ADR 0029 and `spec/files.md`) keeps the content and the rows; the module of the record keeps the operations and says whose files they are.

```bash
java eolent/Eolent.java attachments add Contracts Contract        # an entity that exists
java eolent/Eolent.java entity add Memo --module Contracts --attachments --field title:string:required   # a new one
```

Both write `<Entity>FilesController`, its test, the four operations and the dependency in `module.json`, and put the files module into the application. The entity needs its update operation: who may change a record may add and remove its files, and who may read it lists and downloads them.

| Operation | Method and path | Permission |
|---|---|---|
| list | `GET /api/v1/<plural>/{id}/files` | Read |
| add one file | `POST /api/v1/<plural>/{id}/files` (multipart, the part `file`) | Update |
| download | `GET /api/v1/<plural>/{id}/files/{fileId}/content` | Read |
| remove | `DELETE /api/v1/<plural>/{id}/files/{fileId}` | Update |

- **Where the content is**: a folder, `eolent.files.folder` (`EOLENT_FILES_FOLDER`; `./files` under the dev profile only). The host does not start without it. In production keep it on a volume that is backed up together with the database: a restore needs both.
- **Or an S3-compatible bucket**: `eolent.files.s3.bucket` (`EOLENT_FILES_S3_BUCKET`) selects it instead of the folder; naming both stops the start. Also `endpoint` (a store that is not AWS), `region`, `prefix` (a shared bucket), `path-style` (many stores need `true`) and `access-key` and `secret-key` (a secret of the deployment, from the environment; both empty uses the credentials of the machine, for example an AWS role). The host does not start when it cannot write, read and remove an object in the bucket. The keys of the content are the tenant id and a random id under the prefix, content always passes through the application (no link with a token goes to a browser), and a file is read in parts of 8 MiB, so a large file is not held in memory. **Switching is for an application that has no files yet.** Files already in the folder are not moved, and nothing in Eolent moves them: after the switch their rows point at keys that are not in the bucket, so opening one fails as a store failure. To switch an application that has files, stop it, copy each file from the folder to the bucket under the key `<prefix>/<tenant>/<name>` (the folder holds it as `<tenant>/<first two characters of name>/<name>`: the folder in the middle goes), check that the number of objects equals the number of rows of `eolent_files`, and only then switch and start it. **The files are then not in the database backup**: the bucket needs its own versioning, and two lifecycle rules: one that expires noncurrent versions at least 7 days after they became noncurrent (and no sooner than the oldest database backup you may restore), and one that aborts incomplete multipart uploads after 7 days. The application keeps removed content 7 days and then deletes it; in a versioned bucket that only adds a delete marker, so without the first rule the bucket grows without limit, and the count of the rule starts at that delete. The application aborts an upload it could not finish; the second rule is for the ones a crash leaves, which are not objects and which the cleanup cannot list. Without versioning a restore of the database to an earlier moment finds no file that was removed since. Grant the keys the right to list, read, write and delete under the prefix and nothing else, and turn on the bucket's own encryption: the application does not encrypt files.
- **Limits**: the settings `Files.Upload.MaxBytes` (25 MB by default; the servlet container has a cap of its own, `eolent.files.max-request-bytes`, 256 MiB by default, and the lower of the two wins: raise both for bigger files) and `Files.Upload.AllowedTypes` (extensions); the content must be of the type its extension says. Another outside check, a virus scanner, is a `FileScanner` bean.
- **Audit**: adding and removing are audited like any change, and every opening of a file leaves a `read` entry before the first byte is sent, so the audit module must be installed (it is in every generated application).
- **Deleting the record** removes its files in the same unit of work (the files module's deletion handler sees the entities the unit of work deletes); a row removed by SQL needs `RecordFiles.removeAll`. Removed content is kept 7 days, then the cleanup deletes it.
- **A state that refuses changes**: when a record in some state refuses an update, refuse its files too, in `<Entity>FilesController.owner`.
