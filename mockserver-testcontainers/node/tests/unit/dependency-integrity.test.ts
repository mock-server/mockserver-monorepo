import * as fs from "fs";
import * as os from "os";
import * as path from "path";

/**
 * Guards the dependency resolution this module pins through `overrides`.
 *
 * CVE-2026-14257 (GHSA-mh99-v99m-4gvg) is a denial of service in
 * brace-expansion <= 5.0.7, patched only in 5.0.8. The obvious remedy — a blanket
 * `"brace-expansion": "^5.0.8"` override — is WRONG here: 5.x changed the CommonJS
 * export from a callable function to an object (`{ expand, EXPANSION_MAX, ... }`),
 * while minimatch 3.x/5.x/9.x all call it as `expand(pattern)`. Forcing 5.0.8 under
 * those minimatch versions makes every BRACE pattern throw
 * "TypeError: expand is not a function", which crashes `archiver.glob()` — the path
 * testcontainers uses to copy files into a container.
 *
 * That breakage is invisible to the rest of the suite because minimatch
 * short-circuits patterns containing no "{", so plain globs keep working and
 * `npm audit` reports a clean tree. These tests exercise a brace pattern
 * specifically, so the silent half of that failure mode cannot come back.
 */
describe("dependency integrity (unit)", () => {
  const bracePattern = "*.{txt,md}";

  // Finds the copy each package in `chain` loads, using Node's node_modules walk from
  // the previous package's directory, so the check holds whether npm nests or hoists it.
  const resolveCopy = (chain: string[]): string => {
    let dir = path.resolve(__dirname, "..", "..");
    for (const pkg of chain) {
      let from = dir;
      while (!fs.existsSync(path.join(from, "node_modules", pkg, "package.json"))) {
        const parent = path.dirname(from);
        if (parent === from) throw new Error(`cannot resolve ${chain.join(" > ")}`);
        from = parent;
      }
      dir = path.join(from, "node_modules", pkg);
    }
    return dir;
  };
  const archiverUtilsGlob = ["archiver-utils", "glob"];
  const archiverUtilsMinimatch = ["archiver-utils", "glob", "minimatch"];
  const readdirGlobMinimatch = ["readdir-glob", "minimatch"];

  it("expands brace patterns through every runtime minimatch copy", () => {
    for (const [name, chain] of [
      ["archiver-utils", archiverUtilsMinimatch],
      ["readdir-glob", readdirGlobMinimatch],
    ] as [string, string[]][]) {
      // eslint-disable-next-line @typescript-eslint/no-var-requires
      const mod: { minimatch: (f: string, p: string) => boolean } = require(resolveCopy(chain));
      expect([name, mod.minimatch("c.md", bracePattern)]).toEqual([name, true]);
      expect([name, mod.minimatch("a.txt", bracePattern)]).toEqual([name, true]);
      expect([name, mod.minimatch("skip.bin", bracePattern)]).toEqual([name, false]);
    }
  });

  it("keeps the runtime glob and minimatch copies on patched releases", () => {
    // GHSA-g3hv-75wg-m249 and GHSA-c859-jr93-m5j4 (minimatch <= 11.0.7), GHSA-3g3m-2fjr-6pw4 (glob 9.0.0 - 14.0.1),
    // GHSA-c6wh-w8c3-cv3g (glob <= 14.0.5) and GHSA-w4g8-mp59-hhc3 (glob 9.2.0 - 15.0.13) are fixed only on
    // the newest majors, so `overrides` pins archiver's copies to them.
    const versionOf = (chain: string[]): number[] =>
      // eslint-disable-next-line @typescript-eslint/no-var-requires
      (require(path.join(resolveCopy(chain), "package.json")).version as string)
        .split(".")
        .map(Number);
    const atLeast = (actual: number[], floor: number[]): boolean => {
      for (let i = 0; i < floor.length; i++) {
        if (actual[i] !== floor[i]) return actual[i] > floor[i];
      }
      return true;
    };

    for (const [chain, floor] of [
      [archiverUtilsGlob, [15, 0, 14]],
      [archiverUtilsMinimatch, [11, 0, 8]],
      [readdirGlobMinimatch, [11, 0, 8]],
    ] as [string[], number[]][]) {
      const name = chain.join(" > ");
      expect([name, atLeast(versionOf(chain), floor)]).toEqual([name, true]);
    }
  });

  it("bounds brace expansion so a pathological pattern cannot exhaust memory", () => {
    // eslint-disable-next-line @typescript-eslint/no-var-requires
    const braceExpansion = require("brace-expansion");
    const expand: (p: string) => string[] =
      typeof braceExpansion === "function" ? braceExpansion : braceExpansion.expand;

    // 2^20 expansions if unbounded; the patched release caps the result instead.
    const expanded = expand("{a,b}".repeat(20));
    expect(expanded.length).toBeLessThan(2 ** 20);
  });

  it("expands file patterns through archiver-utils' glob.sync call", () => {
    // archiver-utils calls `glob.sync(pattern, options)`, so a glob major that drops `sync` breaks it.
    // eslint-disable-next-line @typescript-eslint/no-var-requires
    const archiverUtils = require(resolveCopy(["archiver-utils"]));
    const dir = fs.mkdtempSync(path.join(os.tmpdir(), "mockserver-expand-"));
    for (const file of ["a.txt", "b.txt", "c.md", "skip.bin"]) {
      fs.writeFileSync(path.join(dir, file), "contents");
    }

    expect(archiverUtils.file.expand({ cwd: dir }, [bracePattern]).sort()).toEqual(["a.txt", "b.txt", "c.md"]);
  });

  it("archives files selected by a brace glob pattern", async () => {
    // eslint-disable-next-line @typescript-eslint/no-var-requires
    const archiver = require("archiver");

    const dir = fs.mkdtempSync(path.join(os.tmpdir(), "mockserver-archive-"));
    for (const file of ["a.txt", "b.txt", "c.md", "skip.bin"]) {
      fs.writeFileSync(path.join(dir, file), "contents");
    }
    const target = path.join(dir, "out.tar");

    const bytesWritten = await new Promise<number>((resolve, reject) => {
      const output = fs.createWriteStream(target);
      const archive = archiver("tar");
      archive.on("error", reject);
      output.on("close", () => resolve(fs.statSync(target).size));
      archive.pipe(output);
      archive.glob(bracePattern, { cwd: dir });
      archive.finalize().catch(reject);
    });

    expect(bytesWritten).toBeGreaterThan(0);
  });
});
