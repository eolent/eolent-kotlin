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

- **Where the content is**: a folder, `eolent.files.folder` (`EOLENT_FILES_FOLDER`; `./files` under the dev profile only). The host does not start without it. In production keep it on a volume that is backed up together with the database: a restore needs both. The deployment that `eolent new` writes does this: its `deploy/compose.yaml` mounts the volume `files` at `/files` and sets `EOLENT_FILES_FOLDER`, `deploy/backup.sh` copies the files that have a row (with a list of their checksums), and `restore.sh` and `restore-drill.sh` check and restore them (`DEPLOYMENT.md`, "Files of records").
- **Or an S3-compatible bucket**: `eolent.files.s3.bucket` (`EOLENT_FILES_S3_BUCKET`) selects it instead of the folder; naming both stops the start. Also `endpoint` (a store that is not AWS), `region`, `prefix` (a shared bucket), `path-style` (many stores need `true`) and `access-key` and `secret-key` (a secret of the deployment, from the environment; both empty uses the credentials of the machine, for example an AWS role). The host does not start when it cannot write, read and remove an object in the bucket. The keys of the content are the tenant id and a random id under the prefix, content always passes through the application (no link with a token goes to a browser), and a file is read in parts of 8 MiB, so a large file is not held in memory. **Switching is for an application that has no files yet.** Files already in the folder are not moved, and nothing in Eolent moves them: after the switch their rows point at keys that are not in the bucket, so opening one fails as a store failure. To switch an application that has files, stop it and copy the files that have a row in `eolent_files` (and only those: content of removed files still waiting for the cleanup, and the remains of failed uploads, have no row and are not needed) from the folder to the bucket. The key of a file is `<tenant>/<name>` with no prefix set and `<prefix>/<tenant>/<name>` with one (no slash at either end of the prefix); the folder holds the same file as `<tenant>/<first two characters of name>/<name>`, so the folder in the middle goes. Then check that every row has an object under its key **and that its size and checksum equal the file's** (for example by comparing a SHA-256 of each file with one of the object read back; the bucket's own checksum is not the same thing for an object copied in parts), and only then switch and start the application. **The files are then not in the database backup**: the bucket needs its own versioning, and two lifecycle rules: one that expires noncurrent versions at least 7 days after they became noncurrent (and no sooner than the oldest database backup you may restore), and one that aborts incomplete multipart uploads after 7 days. The application keeps removed content 7 days and then deletes it; in a versioned bucket that only adds a delete marker, so without the first rule the bucket grows without limit, and the count of the rule starts at that delete. The application aborts an upload it could not finish; the second rule is for the ones a crash leaves, which are not objects and which the cleanup cannot list. Without versioning a restore of the database to an earlier moment finds no file that was removed since. Grant the keys the right to list, read, write and delete under the prefix and nothing else, and turn on the bucket's own encryption: the application does not encrypt files.
- **Limits**: the settings `Files.Upload.MaxBytes` (25 MB by default; the servlet container has a cap of its own, `eolent.files.max-request-bytes`, 256 MiB by default, and the lower of the two wins: raise both for bigger files) and `Files.Upload.AllowedTypes` (extensions); the content must be of the type its extension says. Another outside check, a virus scanner, is a `FileScanner` bean.
- **Audit**: adding and removing are audited like any change, and every opening of a file leaves a `read` entry before the first byte is sent, so the audit module must be installed (it is in every generated application).
- **Deleting the record** removes its files in the same unit of work (the files module's deletion handler sees the entities the unit of work deletes); a row removed by SQL needs `RecordFiles.removeAll`. Removed content is kept 7 days, then the cleanup deletes it.
- **A state that refuses changes**: when a record in some state refuses an update, refuse its files too, in `<Entity>FilesController.owner`.

## Public pictures

A JPEG or PNG among a record's files can be published at an address that opens without sign-in (hub `spec/files.md` section 8, ADR 0053). Give the entity `"publicImages": true` and the permission `<Module>.<Plural>.PublishImages` in `module.json`, and add two operations to the files controller: `PUT` and `DELETE .../files/{fileId}/public-image`, with that permission, `alsoRequires` the record's update, calling `RecordFilesApi.publish` and `unpublish`. The files module answers `GET /api/v1/public-images/{token}` itself.

- What is published is a new copy made with the JDK's image reader and writer (the module `java.desktop` of the runtime): turned upright, in sRGB, scaled to `Files.Public.MaxSide` (1600), with no metadata of the original. A JPEG in CMYK is refused.
- The address ends when the picture is taken back, its file removed or its record deleted; a soft delete hides it until the record is restored. A browser or a proxy may keep it for `Files.Public.CacheSeconds` (3600).
- `eolent.files.public.base-url` (https, no path) gives pictures a host name of their own, which then answers nothing else. `eolent.files.public.requests-per-minute` (600) limits one client address, counted by each instance for itself; behind a proxy, set `server.forward-headers-strategy=native` so that the address is the client's (the deployment kit of `eolent new` does; in an application made before, add `SERVER_FORWARDHEADERSSTRATEGY: native` to the `host` service of `deploy/compose.yaml`).
- **After a restore of the database**, publications withdrawn since the backup are public again: withdraw them once more.

## Files from another module's code

A module that keeps files on its records through code, not only through the four operations of an entity (a mail module that stores attachments of received mail, a contract module that attaches a generated PDF), depends on `eolent-files-contracts` and injects `RecordFileService`. The contract holds `FileOwner` (the audit resource type of the record, `Contracts.Contract`, and its id), `FileUpload`, `RecordFile` (what another module sees of a file: never the storage key or the checksum), `FilePage` and the service:

```kotlin
class ContractDocuments(private val files: RecordFileService, private val unitOfWork: UnitOfWork) {
    fun attach(contractId: UUID, name: String, pdf: InputStream): RecordFile =
        unitOfWork.run { outbox -> files.add(FileOwner("Contracts.Contract", contractId), FileUpload(name, pdf), outbox) }
}
```

- `add` checks and stores the content completely, then adds the row, its audit entry and `files.file.added` to the caller's unit of work. Content of a unit of work that never commits is cleaned up later. A refused name, type, size or content is `400 Eolent.Validation` with the items of the module's own operations; a store or scanner that cannot answer is `503`.
- `remove` and `removeAll` join the unit of work too. When the row of a record is deleted through the unit of work its files go with it by themselves (`RecordWithFiles`); call `removeAll` only where rows are deleted by a query.
- `open` writes the audit entry of the reading, in a transaction of its own, before the first byte.
- The service checks the tenant and that a file belongs to the record, and **not a permission**: code that acts for a signed-in person first reads the record with that person's permissions. A file is never found by its id alone.
- The files module's own types (`StoredFile`, `RecordFiles`, `PreparedFile`) are not the contract: another module never imports them (hub ADR 0004).
