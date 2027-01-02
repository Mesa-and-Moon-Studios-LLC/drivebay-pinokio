import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import test from "node:test";
import { handleDav, parseRange } from "../app/src/lib/files/linked-dav.mjs";
import {
  describeFailure,
  joinDavPath,
  normalizeDavPath,
  parentDavPath,
  parseMultistatus,
  sortEntries,
  uniqueName,
} from "../app/src/lib/files/explorer-dav.mjs";

function setup() {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "explorer-dav-"));
  fs.writeFileSync(path.join(dir, "a.txt"), "0123456789");
  fs.mkdirSync(path.join(dir, "sub"));
  const call = async (method, urlPath, extra = {}) => {
    let result = handleDav({
      method,
      urlPath,
      headers: extra.headers || {},
      body: extra.body || Buffer.alloc(0),
      pairState: { tokens: [] },
      remoteIsPrivate: true,
      publicWrite: true,
      shares: [],
      fullAccess: { roots: [{ path: dir, name: "Home" }], policy: { allowUpload: true, allowDelete: true, allowRename: true, allowCreateFolder: true } },
      serverMode: true,
      trusted: true,
      ...extra.opts,
    });
    result = await result;
    if (typeof result.perform === "function") result = await result.perform();
    return result;
  };
  return { dir, call };
}

test("parseRange handles open, suffix and bad ranges", () => {
  assert.deepEqual(parseRange("bytes=2-5", 10), { start: 2, end: 5 });
  assert.deepEqual(parseRange("bytes=7-", 10), { start: 7, end: 9 });
  assert.deepEqual(parseRange("bytes=-3", 10), { start: 7, end: 9 });
  assert.equal(parseRange("bytes=20-30", 10), "bad");
  assert.equal(parseRange(undefined, 10), null);
});

test("GET streams a byte range with 206 and the right headers", async () => {
  const { call } = setup();
  const res = await call("GET", "/dav/Home/a.txt", { headers: { range: "bytes=2-4" } });
  assert.equal(res.status, 206);
  assert.equal(res.headers["content-range"], "bytes 2-4/10");
  assert.equal(res.headers["content-length"], "3");
  assert.equal(res.fileStart, 2);
  assert.equal(res.fileEnd, 4);
  const full = await call("GET", "/dav/Home/a.txt");
  assert.equal(full.status, 200);
  assert.match(full.headers["content-type"], /text\/plain/);
  const bad = await call("GET", "/dav/Home/a.txt", { headers: { range: "bytes=50-60" } });
  assert.equal(bad.status, 416);
});

test("without server mode a GET still returns the bytes in the body", async () => {
  const { call } = setup();
  const res = await call("GET", "/dav/Home/a.txt", { headers: { range: "bytes=1-3" }, opts: { serverMode: false } });
  assert.equal(Buffer.from(res.body).toString(), "123");
});

test("COPY copies a folder tree and honours Overwrite: F", async () => {
  const { dir, call } = setup();
  fs.writeFileSync(path.join(dir, "sub", "x.txt"), "x");
  const ok = await call("COPY", "/dav/Home/sub", { headers: { destination: "/dav/Home/sub2", overwrite: "F" } });
  assert.equal(ok.status, 201);
  assert.equal(fs.readFileSync(path.join(dir, "sub2", "x.txt"), "utf8"), "x");
  const again = await call("COPY", "/dav/Home/sub", { headers: { destination: "/dav/Home/sub2", overwrite: "F" } });
  assert.equal(again.status, 412);
});

test("COPY is refused when uploads are off", async () => {
  const { dir, call } = setup();
  const res = await call("COPY", "/dav/Home/a.txt", {
    headers: { destination: "/dav/Home/b.txt" },
    opts: { fullAccess: { roots: [{ path: dir, name: "Home" }], policy: { allowUpload: false, allowDelete: true, allowRename: true, allowCreateFolder: true } } },
  });
  assert.equal(res.status, 403);
  assert.equal(fs.existsSync(path.join(dir, "b.txt")), false);
});

test("PROPFIND on the root reports drive sizes", async () => {
  const { call } = setup();
  const res = await call("PROPFIND", "/dav/", { headers: { depth: "1" } });
  assert.equal(res.status, 207);
  const parsed = parseMultistatus(Buffer.from(res.body).toString(), "/dav", "/");
  const home = parsed.entries.find((e) => e.name === "Home");
  assert.ok(home, "Home share listed");
  assert.ok(home.quota && home.quota.total > 0 && home.quota.free >= 0);
  assert.equal(home.access, "rw");
});

test("PUT in server mode hands back the target to stream into, and refuses a folder", async () => {
  const { dir, call } = setup();
  const res = await call("PUT", "/dav/Home/new.bin");
  assert.equal(res.status, 201);
  assert.equal(res.writeTo, path.join(dir, "new.bin"));
  const folder = await call("PUT", "/dav/Home/sub");
  assert.equal(folder.status, 409);
});

test("path helpers", () => {
  assert.equal(normalizeDavPath("/a/../b//c/"), "/b/c");
  assert.equal(joinDavPath("/", "x"), "/x");
  assert.equal(joinDavPath("/a", "x"), "/a/x");
  assert.equal(parentDavPath("/a/b"), "/a");
  assert.equal(parentDavPath("/"), null);
  assert.equal(uniqueName("a.txt", new Set(["a.txt", "a (2).txt"])), "a (3).txt");
  assert.equal(uniqueName("dir", new Set(["dir"])), "dir (2)");
});

test("sortEntries keeps folders first and sorts naturally", () => {
  const rows = [
    { name: "b10", directory: false, size: 5 },
    { name: "b2", directory: false, size: 50 },
    { name: "zdir", directory: true, size: 0 },
  ];
  assert.deepEqual(sortEntries(rows).map((r) => r.name), ["zdir", "b2", "b10"]);
  assert.deepEqual(sortEntries(rows, "size", "desc").map((r) => r.name), ["zdir", "b2", "b10"]);
});

test("describeFailure gives clear messages", () => {
  assert.equal(describeFailure(504).code, "offline");
  assert.equal(describeFailure(403, "Read-only").message, "Read-only");
  assert.equal(describeFailure(507).code, "space");
});
