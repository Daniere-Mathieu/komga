# Encryption at rest

Komga can encrypt the data it stores in its configuration directory. This is disabled by default.

## What is encrypted

| Data                                                                                                | Encrypted | Notes                                                                                                                                                    |
|-----------------------------------------------------------------------------------------------------|-----------|----------------------------------------------------------------------------------------------------------------------------------------------------------|
| Main database (users, API keys, metadata, read progress, thumbnails), tasks and sessions databases  | Yes       | [SQLCipher 4](https://www.zetetic.net/sqlcipher/design/) format: AES-256 and HMAC-SHA512. Includes the `-wal` files.                                     |
| Search index                                                                                        | Yes       | AES-256-GCM. File names and sizes are visible.                                                                                                           |
| **Your books, and their sidecars**                                                                  | **No**    | Use an encrypted filesystem.                                                                                                                             |
| Log files                                                                                           | No        | They contain file paths and user emails. Set `logging.file.name` to a path on an encrypted filesystem.                                                   |
| Temporary files                                                                                     | No        | Uploads and Kobo conversions are written to the temporary directory. Use `-Djava.io.tmpdir` to set it to a `tmpfs`, or to an encrypted filesystem.        |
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

Set only the previous key, without any `key` or `key-file`. Databases are decrypted during startup, the previous key can be removed afterwards. This is also required before going back to a version of Komga that does not support encryption.

## Opening an encrypted database

Any tool compatible with SQLCipher 4 can open the databases using the default settings, for example with the `sqlcipher` command line:

```sql
PRAGMA key = 'your key';
SELECT * FROM LIBRARY;
```
