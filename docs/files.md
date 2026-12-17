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
- **Limits**: the settings `Files.Upload.MaxBytes` (25 MB by default; the servlet container has a cap of its own, `eolent.files.max-request-bytes`, 256 MiB by default, and the lower of the two wins: raise both for bigger files) and `Files.Upload.AllowedTypes` (extensions); the content must be of the type its extension says. Another outside check, a virus scanner, is a `FileScanner` bean.
- **Audit**: adding and removing are audited like any change, and every opening of a file leaves a `read` entry before the first byte is sent, so the audit module must be installed (it is in every generated application).
- **Deleting the record** removes its files in the same unit of work (the files module's deletion handler sees the entities the unit of work deletes); a row removed by SQL needs `RecordFiles.removeAll`. Removed content is kept 7 days, then the cleanup deletes it.
- **A state that refuses changes**: when a record in some state refuses an update, refuse its files too, in `<Entity>FilesController.owner`.
