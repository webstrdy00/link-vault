import assert from "node:assert/strict";
import { mkdtempSync, rmSync, symlinkSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";

export function temporaryDirectory(t, parent = tmpdir()) {
  const directory = mkdtempSync(join(parent, "link-vault-cli-test-"));
  t.after(() => rmSync(directory, { recursive: true, force: true }));
  return directory;
}

export function assertFailure(execution, code) {
  assert.equal(execution.status, 1);
  assert.equal(execution.stdout, "");
  assert.equal(execution.stderr, `${code}\n`);
}

export function createDirectoryAlias(t, target, alias) {
  try {
    symlinkSync(
      target,
      alias,
      process.platform === "win32" ? "junction" : "dir",
    );
    return true;
  } catch (error) {
    if (["EPERM", "EACCES", "ENOTSUP"].includes(error.code)) {
      t.skip("Host does not permit directory symlinks or junctions.");
      return false;
    }
    throw error;
  }
}
