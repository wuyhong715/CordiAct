// Shared private SQLite opening policy for the local queue and read receipts.
import { closeSync, constants, fstatSync, openSync } from "node:fs";
import { DatabaseSync } from "node:sqlite";
export function privateDatabase(path: string) {
  const fd = openSync(
    path,
    constants.O_RDWR |
      constants.O_NOFOLLOW |
      constants.O_CREAT |
      constants.O_NONBLOCK,
    0o600,
  );
  try {
    const file = fstatSync(fd);
    if (
      !file.isFile() ||
      file.nlink !== 1 ||
      file.uid !== process.getuid?.() ||
      (file.mode & 0o077) !== 0
    )
      throw Error("invalid private database");
  } finally {
    closeSync(fd);
  }
  const db = new DatabaseSync(path, { timeout: 3000 });
  try {
    db.exec("PRAGMA trusted_schema=OFF; PRAGMA secure_delete=ON");
    return db;
  } catch (e) {
    db.close();
    throw e;
  }
}
