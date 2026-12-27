# Encryption at rest

Komga can encrypt the data it stores in its configuration directory, and your books. This is disabled by default.

## What is encrypted

| Data                                                                                                | Encrypted | Notes                                                                                                                                                    |
|-----------------------------------------------------------------------------------------------------|-----------|----------------------------------------------------------------------------------------------------------------------------------------------------------|
| Main database (users, API keys, metadata, read progress, thumbnails), tasks and sessions databases  | Yes       | [SQLCipher 4](https://www.zetetic.net/sqlcipher/design/) format: AES-256 and HMAC-SHA512. Includes the `-wal` files.                                     |
| Search index                                                                                        | Yes       | AES-256-GCM. File names and sizes are visible.                                                                                                           |
| Your books                                                                                          | Optional  | For each library. See [Encrypted books](#encrypted-books).                                                                                               |
| Local artwork and `series.json` stored next to your books                                           | Optional  | Same as your books.                                                                                                                                      |
| Other files in your library folders                                                                 | No        | Use an encrypted filesystem.                                                                                                                             |
| Log files                                                                                           | No        | They contain file paths and user emails. Set `logging.file.name` to a path on an encrypted filesystem.                                                   |
| Temporary files                                                                                     | No        | Uploaded images and Kobo conversions are written to the temporary directory. Use `-Djava.io.tmpdir` to set it to a `tmpfs`, or to an encrypted filesystem.        |
| `application.yml` and custom fonts                                                                  | No        | `application.yml` may contain OAuth2 client secrets.                                                                                                     |

If you need everything to be encrypted, use full disk encryption (LUKS, BitLocker, FileVault, ZFS native encryption…) instead of, or in addition to, this feature.

Encryption protects against someone getting a copy of your disk or of your backups. It does not protect against someone who has access to the running server, as the key is in memory, nor if the key is stored next to the data.

## Enabling encryption

1. Stop Komga, and **back up your configuration directory**.
2. Generate a key, and store a copy in a safe place, like a password manager. **If you lose the key, the data cannot be recovered.**

   ```bash
   openssl rand -base64 32
   ```

3. Configure the key using one of the following. It must be at least 16 characters long.

   | Property                  | Environment variable       | Description                                     |
   |---------------------------|----------------------------|-------------------------------------------------|
   | `komga.encryption.key`      | `KOMGA_ENCRYPTION_KEY`     | The key                                         |
   | `komga.encryption.key-file` | `KOMGA_ENCRYPTION_KEYFILE` | Path to a file containing the key (recommended) |

   Do not store the key in the configuration directory. For example, with Docker Compose:

   ```yaml
   services:
     komga:
       image: gotson/komga
       environment:
         KOMGA_ENCRYPTION_KEYFILE: /run/secrets/komga_key
       secrets:
         - komga_key
   secrets:
     komga_key:
       file: /somewhere/else/komga_key
   ```

4. Start Komga. Existing databases are encrypted during startup, and the search index is rebuilt. This needs free disk space equal to the size of your largest database.

The original databases are replaced, but their content may still be recoverable from the disk, especially on SSD or on filesystems with snapshots. Your existing backups are not encrypted either.

## Changing the key

Set the new key, and set the old one with `komga.encryption.previous-key` (`KOMGA_ENCRYPTION_PREVIOUSKEY`) or `komga.encryption.previous-key-file` (`KOMGA_ENCRYPTION_PREVIOUSKEYFILE`). Databases are converted during startup, the previous key can be removed afterwards.

## Disabling encryption

Set only the previous key, without any `key` or `key-file`. Databases are decrypted during startup, the previous key can be removed afterwards, unless you have [encrypted books](#encrypted-books), which stay encrypted. This is also required before going back to a version of Komga that does not support encryption.

## Opening an encrypted database

Any tool compatible with SQLCipher 4 can open the databases using the default settings, for example with the `sqlcipher` command line:

```sql
PRAGMA key = 'your key';
SELECT * FROM LIBRARY;
```

## Encrypted books

Komga can encrypt the books of a library, and the files stored next to them that it uses: local artwork, and the `series.json` files of Mylar. This is disabled by default, and can be enabled for each library once an encryption key is configured.

**Enabling it replaces your existing files by encrypted ones, that other programs cannot open. Make sure that you have a backup of your books and of your encryption key.**

To enable it, edit the library in the web interface, and check _Encrypt books and local artwork_ in the _Options_ tab. You can also use the API with an administrator account:

```bash
curl -u 'admin@example.org' -X PATCH -H 'Content-Type: application/json' -d '{"encryptBooks": true}' https://komga.example.org/api/v1/libraries/LIBRARY_ID
```

Existing books are encrypted one by one in the background, after other tasks. Books that are later added to the library folder are encrypted after the next scan. Books imported by Komga are encrypted directly. Local artwork and `series.json` are handled the same way.

- Each encrypted file is verified before it replaces the original. If Komga is stopped, it continues after the next start.
- The library needs enough free space for a second copy of its largest book. With hardlinks or snapshots, the original files still use space.
- The date and permissions of the files are kept, as well as their group and owner if Komga is allowed to.
- The original files are deleted, but their content may still be recoverable from the disk.
- Files outside the library, that are only reachable with symbolic links, are never modified. They stay unencrypted, and a warning is written in the logs. Symbolic links to a file are always skipped.
- Backup programs will see all the books as changed, and Kobo devices may download them again.

### What to expect

- File names, dates and approximate sizes stay visible.
- Other programs cannot open encrypted books. Books downloaded from Komga are not encrypted.
- If another program writes a new artwork or `series.json`, it is encrypted after the next scan. Mylar cannot read an encrypted `series.json`.
- Artwork that you upload in Komga is stored in the database, not in the library.
- Books that you upload from the browser are encrypted while they are received, Komga never writes them unencrypted on the server. Use HTTPS to also protect them on the network.
- A reverse proxy can write the books that pass through it on its own disk, unencrypted. nginx does it by default, for uploads and downloads. To prevent it, add this to the `location` of Komga:

  ```nginx
  proxy_request_buffering off;
  proxy_max_temp_file_size 0;
  ```
- When importing with hardlinks, an encrypted copy is created instead. With hardlinks or copies, the original file is still there, and is not encrypted. With moves, the original is deleted once the encrypted book has been verified, but its content may still be recoverable from the disk.
- Encrypted books cannot be converted to KEPUB for Kobo devices, they are sent as EPUB.
- Books are decrypted in memory, the decrypted content is never written to disk by Komga.

### Decrypting books

When encryption is disabled for a library, encrypted books stay encrypted and can still be read, but other books are not encrypted anymore. To decrypt all the files of the library, check _Decrypt existing files_ when you disable encryption in the web interface. It runs in the background, with the same safeguards.

If encryption is already disabled, or if you prefer to use the API:

```bash
curl -u 'admin@example.org' -X PATCH -H 'Content-Type: application/json' -d '{"encryptBooks": false}' https://komga.example.org/api/v1/libraries/LIBRARY_ID
```

```bash
curl -u 'admin@example.org' -X POST https://komga.example.org/api/v1/libraries/LIBRARY_ID/decrypt-books
```

### Library keys

Each library has its own random key, used to encrypt books with AES-256-GCM. The library key is itself protected by your encryption key, and is stored in the file `.komga-encryption` at the root of the library, and in the database.

- **You need your encryption key, and either `.komga-encryption` or the database, to read the books.** Include `.komga-encryption` in your backups.
- If `.komga-encryption` is deleted, Komga writes it again during the next scan or restart.
- When [changing the key](#changing-the-key), only `.komga-encryption` is updated, not the books. Libraries that are not accessible at that time are updated during the next scan. Older copies of `.komga-encryption`, for example in your backups, still need the old encryption key.
- **Removing the encryption key does not decrypt books.** Keep it as long as you have encrypted books.

### Recovering books

Encrypted books, artwork and `series.json` can be decrypted without starting Komga, and without its database:

```bash
KOMGA_ENCRYPTION_KEYFILE=/path/to/key java -jar komga.jar decrypt-books /path/to/library /path/to/destination
```

With Docker, mount the library, the destination and the key, then add `decrypt-books /source /destination` after the name of the image.

- The source can be a library, any directory inside it, or a single book. It is never modified.
- Files that already exist in the destination are skipped, so the command can be run again if interrupted.
- Files that are not encrypted are not copied.
- If `.komga-encryption` is not in the source or its parent directories, use `--library-key /path/to/.komga-encryption`.
- The exit code is `0` if all the books were decrypted, `1` if some could not be, and `2` if the arguments or the key are invalid.
