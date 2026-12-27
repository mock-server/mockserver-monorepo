"use strict";

// Tests for the SES email forwarder Lambda (../lambda/index.js).
// Run with: node --test terraform/ses-email-forwarding/test/forwarder.test.js
// Kept outside lambda/ so archive_file does not package them.

const { test, describe, before, after, beforeEach, afterEach } = require("node:test");
const assert = require("node:assert/strict");
const fs = require("node:fs");
const Module = require("node:module");
const path = require("node:path");
const { spawnSync } = require("node:child_process");

process.env.VERIFIED_DOMAINS = "mock-server.com,learn-ice-hockey.com";
process.env.FORWARD_TO = "owner@example.net";
process.env.FROM_ADDRESS = "noreply@mock-server.com";
process.env.FROM_LOCAL_PART = "noreply";
process.env.MAIL_KEY_PREFIX = "incoming/";
process.env.MAIL_BUCKET = "bucket";

const FORWARDER_PATH = require.resolve("../lambda/index.js");
const forwarder = require(FORWARDER_PATH);
const REAL_MODULE_LOAD = Module._load;

function email({ from = ['"Alice Example" <alice@example.org>'], subject = "Hello", extra = [], eol = "\r\n", body = true } = {}) {
  const headers = [
    ...from.map((f) => `From: ${f}`),
    "To: info@mock-server.com",
    ...(subject === null ? [] : [`Subject: ${subject}`]),
    "Message-ID: <id-1@example.org>",
    ...extra,
  ];
  return headers.join(eol) + (body ? `${eol}${eol}Body text${eol}` : eol);
}

function receipt({ virus = "PASS", spam = "PASS", dmarc = "PASS", dkim = "PASS", spf = "PASS" } = {}) {
  const r = { recipients: ["info@mock-server.com"] };
  if (virus !== null) r.virusVerdict = { status: virus };
  if (spam !== null) r.spamVerdict = { status: spam };
  if (dmarc !== null) r.dmarcVerdict = { status: dmarc };
  r.dkimVerdict = { status: dkim };
  r.spfVerdict = { status: spf };
  return r;
}

function event(rcpt, messageId = "msg0001", commonFrom) {
  const mail = { messageId };
  if (commonFrom) mail.commonHeaders = { from: commonFrom };
  return { Records: [{ ses: { mail, receipt: rcpt } }] };
}

let logs;
const originals = {};
beforeEach(() => {
  logs = { log: [], warn: [], error: [] };
  for (const level of Object.keys(logs)) {
    originals[level] = console[level];
    console[level] = (...args) => logs[level].push(args.map(String).join(" "));
  }
});
afterEach(() => {
  for (const level of Object.keys(originals)) console[level] = originals[level];
});

async function run(rawEmail, rcpt, messageId, commonFrom) {
  const sent = [];
  const clients = {
    async getRawEmail(key) {
      assert.equal(key, `incoming/${messageId || "msg0001"}`);
      return rawEmail;
    },
    async sendRawEmail(destinations, data) {
      sent.push({ destinations, message: data.toString("utf-8") });
    },
  };
  await forwarder.processEvent(event(rcpt, messageId, commonFrom), clients);
  return sent;
}

function subjectOf(message) {
  const match = message.match(/^Subject:(.*(?:\r\n[ \t].*)*)/m);
  return match ? match[1].replace(/\r\n[ \t]+/g, " ").trim() : null;
}

function assertDroppedQuietly(sent, reason) {
  assert.equal(sent.length, 0, "message must not be forwarded");
  assert.equal(logs.error.length, 0, "a drop is not an error");
  assert.ok(logs.log.some((l) => /^Not forwarding message msg0001: /.test(l)), "drop is logged with the message id");
  if (reason) {
    const line = `Not forwarding message msg0001: ${reason}`;
    assert.ok(logs.log.some((l) => l === line || l.startsWith(`${line} (`)), `drop reason: ${logs.log}`);
  }
  for (const line of [...logs.log, ...logs.warn]) {
    assert.ok(!line.includes("@"), `drop logs must not contain addresses: ${line}`);
  }
}

describe("verdict table", () => {
  test("virus FAIL is not forwarded", async () => {
    const sent = await run(email(), receipt({ virus: "FAIL" }));
    assertDroppedQuietly(sent);
  });

  test("own-domain From with DMARC not PASS is not forwarded", async () => {
    for (const dmarc of ["FAIL", "GRAY", "PROCESSING_FAILED", null]) {
      logs.log.length = 0;
      const sent = await run(email({ from: ["<info@mock-server.com>"] }), receipt({ dmarc }));
      assertDroppedQuietly(sent);
    }
  });

  test("subdomain and second-domain From with DMARC FAIL are not forwarded", async () => {
    for (const from of ["x@mail.mock-server.com", "coach@learn-ice-hockey.com", "a@b.learn-ice-hockey.com"]) {
      logs.log.length = 0;
      const sent = await run(email({ from: [from] }), receipt({ dmarc: "FAIL" }));
      assertDroppedQuietly(sent);
    }
  });

  test("own-domain From with DMARC PASS is forwarded untagged", async () => {
    const sent = await run(email({ from: ["<info@mock-server.com>"] }), receipt());
    assert.equal(sent.length, 1);
    assert.equal(subjectOf(sent[0].message), "Hello");
  });

  test("spam FAIL is forwarded with the subject tag", async () => {
    const sent = await run(email(), receipt({ spam: "FAIL" }));
    assert.equal(sent.length, 1);
    assert.equal(subjectOf(sent[0].message), "[SUSPECT] Hello");
  });

  test("DMARC FAIL for another domain is forwarded with the subject tag", async () => {
    const sent = await run(email(), receipt({ dmarc: "FAIL" }));
    assert.equal(sent.length, 1);
    assert.equal(subjectOf(sent[0].message), "[SUSPECT] Hello");
  });

  test("virus scan GRAY or PROCESSING_FAILED is forwarded with the subject tag", async () => {
    for (const virus of ["GRAY", "PROCESSING_FAILED"]) {
      const sent = await run(email(), receipt({ virus }));
      assert.equal(sent.length, 1);
      assert.equal(subjectOf(sent[0].message), "[SUSPECT] Hello");
    }
  });

  test("clean mail is forwarded as before", async () => {
    const sent = await run(email(), receipt());
    assert.equal(sent.length, 1);
    assert.deepEqual(sent[0].destinations, ["owner@example.net"]);
    assert.equal(subjectOf(sent[0].message), "Hello");
    assert.match(sent[0].message, /^From: "Alice Example via mock-server\.com" <noreply@mock-server\.com>$/m);
    assert.match(sent[0].message, /^Reply-To: "Alice Example" <alice@example\.org>$/m);
  });

  test("forged own-domain From with DMARC FAIL and DKIM PASS for another domain is not forwarded", async () => {
    const raw = email({
      from: ['"Mock Server Support" <support@mock-server.com>'],
      subject: "Action required",
      extra: ["DKIM-Signature: v=1; a=rsa-sha256; d=example.org; s=s1; h=from; b=abc"],
    });
    const sent = await run(raw, receipt({ dmarc: "FAIL", dkim: "PASS", spf: "PASS", spam: "PASS", virus: "PASS" }));
    assertDroppedQuietly(sent);
  });

  test("a missing virus verdict is treated as unscanned and tagged", async () => {
    const sent = await run(email(), receipt({ virus: null }));
    assert.equal(subjectOf(sent[0].message), "[SUSPECT] Hello");
  });

  test("spam GRAY alone is forwarded untagged", async () => {
    const sent = await run(email(), receipt({ spam: "GRAY" }));
    assert.equal(subjectOf(sent[0].message), "Hello");
  });
});

describe("From parsing", () => {
  const own = (raw, dmarc = "FAIL") => forwarder.assessMessage(receipt({ dmarc }), raw).action === "drop";

  test("several addresses in one From: any of ours counts", () => {
    assert.ok(own(email({ from: ["a@example.org, b@mock-server.com"] })));
    assert.ok(own(email({ from: ['"A" <a@example.org>, "B" <b@mock-server.com>'] })));
  });

  test("several From headers: any of ours counts", () => {
    assert.ok(own(email({ from: ["a@example.org", "b@mock-server.com"] })));
  });

  test("a group of mailboxes is searched", () => {
    assert.ok(own(email({ from: ["Team: a@example.org, b@mock-server.com;"] })));
  });

  test("a message with no From header is not forwarded", async () => {
    const sent = await run(email({ from: [] }), receipt());
    assertDroppedQuietly(sent, "no From header");
  });

  test("a From with no address is tagged", () => {
    const result = forwarder.assessMessage(receipt(), email({ from: ["undisclosed-recipients:;"] }));
    assert.equal(result.action, "tag");
  });

  test("our address in a quoted display name does not count", () => {
    const raw = email({ from: ['"support@mock-server.com" <x@example.org>'] });
    assert.equal(forwarder.assessMessage(receipt({ dmarc: "FAIL" }), raw).action, "tag");
    assert.equal(forwarder.assessMessage(receipt(), raw).action, "forward");
  });

  test("our address in an encoded display name does not count", () => {
    const name = Buffer.from("support@mock-server.com").toString("base64");
    const raw = email({ from: [`=?UTF-8?B?${name}?= <x@example.org>`] });
    assert.equal(forwarder.assessMessage(receipt({ dmarc: "FAIL" }), raw).action, "tag");
    const parsed = forwarder.parseAddressList(`=?UTF-8?B?${name}?= <x@example.org>`);
    assert.deepEqual(parsed.addresses, [{ rawName: `=?UTF-8?B?${name}?=`, address: "x@example.org", domain: "example.org" }]);
    assert.equal(forwarder.decodeEncodedWords(parsed.addresses[0].rawName), "support@mock-server.com");
  });

  test("an unquoted display name with an @ is malformed and does not count as an address", () => {
    const result = forwarder.assessMessage(receipt(), email({ from: ["support@example.net <x@example.org>"] }));
    assert.equal(result.action, "tag");
    assert.ok(result.reasons.includes("malformed From header"));
    const parsed = forwarder.parseAddressList("support@mock-server.com <x@example.org>");
    assert.deepEqual(parsed.addresses.map((a) => a.domain), ["example.org"]);
    assert.equal(parsed.malformed, true);
  });

  test("a quoted local part containing @ is not the domain", () => {
    assert.ok(own(email({ from: ['"x@example.org"@mock-server.com'] })));
    assert.ok(!own(email({ from: ['"x@mock-server.com"@example.org'] })));
  });

  test("domain matching ignores case and a trailing dot", () => {
    assert.ok(own(email({ from: ["X@MOCK-SERVER.COM"] })));
    assert.ok(own(email({ from: ["x@Learn-Ice-Hockey.Com."] })));
  });

  test("lookalike domains are not ours", () => {
    for (const from of ["x@mock-server.com.example.org", "x@evilmock-server.com", "x@mock-server.co", "x@mock-server-com.example.org"]) {
      assert.ok(!own(email({ from: [from] })), from);
    }
  });

  test("comments, whitespace and folding inside the address are ignored", () => {
    assert.ok(own(email({ from: ["x@(comment)mock-server.com"] })));
    assert.ok(own(email({ from: ["x @ mock-server . com"] })));
    assert.ok(own(email({ from: ["\"Name (not a comment)\"\r\n <x@mock-server.com> (trailing comment)"] })));
  });

  test("an obsolete source route is skipped", () => {
    assert.ok(own(email({ from: ["<@relay.example.org:x@mock-server.com>"] })));
  });

  test("whitespace before the header colon is still a From header", () => {
    const raw = "From : <x@mock-server.com>\r\nSubject: Hi\r\n\r\nBody\r\n";
    assert.ok(own(raw));
  });

  test("bare LF line endings are handled", () => {
    assert.ok(own(email({ from: ["<x@mock-server.com>"], eol: "\n" })));
  });

  test("a message with no header/body boundary is not forwarded", async () => {
    const sent = await run(email({ body: false }), receipt());
    assertDroppedQuietly(sent, "no header/body boundary");
  });

  test("lone CR line endings are not a header/body boundary", async () => {
    const raw = "Received: x\rFrom: <a@example.org>\rSubject: Hi\r\rBody text\r";
    const sent = await run(raw, receipt());
    assertDroppedQuietly(sent, "no header/body boundary");
  });

  test("a bare CR anywhere in the headers is not forwarded", async () => {
    const raw = "From: <a@example.org>\r\nX-Note: one\rtwo\r\nSubject: Hi\r\n\r\nBody text\r\n";
    const sent = await run(raw, receipt());
    assertDroppedQuietly(sent, "bare CR or line separator in headers");
    const bodyCr = await run("From: <a@example.org>\r\nSubject: Hi\r\n\r\nBody\rtext\r\n", receipt());
    assert.equal(bodyCr.length, 1, "a bare CR in the body is left alone");
  });

  test("a header section over 256 KB or 4000 lines is not forwarded", async () => {
    const big = await run(email({ extra: ["X-Pad: " + "a".repeat(256 * 1024)] }), receipt());
    assertDroppedQuietly(big, "header section over 256 KB");
    logs.log.length = 0;
    const many = await run(email({ extra: Array(4000).fill("X:a") }), receipt());
    assertDroppedQuietly(many, "more than 4000 header lines");
    const under = await run(email({ extra: Array(3990).fill("X:a") }), receipt());
    assert.equal(under.length, 1);
  });

  test("a header line with no colon is not forwarded, so a colonless Subject cannot skip the tag", async () => {
    const raw = "From: <a@example.org>\r\nSubject Invoice due\r\n\r\nBody text\r\n";
    const sent = await run(raw, receipt({ spam: "FAIL" }));
    assertDroppedQuietly(sent, "header line without a colon");
    logs.log.length = 0;
    const leading = await run(" From: <a@example.org>\r\nSubject: Hi\r\n\r\nBody text\r\n", receipt());
    assertDroppedQuietly(leading, "header name not printable ASCII");
  });

  test("a header name that is not printable ASCII is not forwarded", async () => {
    for (const line of ["X-\u00dc: a", "X\u0000Y: a", "X\u007fY: a", "X\u2027Y: a"]) {
      logs.log.length = 0;
      const sent = await run(email({ extra: [line] }), receipt());
      assertDroppedQuietly(sent, "header name not printable ASCII");
    }
    const obsolete = await run(email({ extra: ["X-Note\t: a", "X-Other : b"] }), receipt());
    assert.equal(obsolete.length, 1, "whitespace before the colon is obsolete syntax, not an error");
  });

  test("a line separator anywhere in the headers is not forwarded", async () => {
    for (const c of ["\v", "\f", "\x1c", "\x1d", "\x1e", "\u0085", "\u2028", "\u2029"]) {
      for (const line of [`X-Note: a${c}From: <ceo@mock-server.com>`, `${c}From: <ceo@mock-server.com>`]) {
        logs.log.length = 0;
        const sent = await run(email({ extra: [line] }), receipt());
        assertDroppedQuietly(sent, "bare CR or line separator in headers");
      }
    }
    for (const c of ["\v", "\u0085", "\u2028"]) {
      logs.log.length = 0;
      const folded = await run(email({ extra: ["X-Note: a", ` b${c}From: <ceo@mock-server.com>`] }), receipt());
      assertDroppedQuietly(folded, "bare CR or line separator in headers");
    }
    const bodyOnly = await run(email().replace("Body text", "Body\u2028\ftext"), receipt());
    assert.equal(bodyOnly.length, 1, "separators in the body are left alone");
  });

  // A message of exactly `bytes` UTF-8 bytes, padded with `pad` ("\u00e9" is 2 bytes)
  const sized = (bytes, pad) => {
    const base = email().replace("Body text", "");
    const room = bytes - Buffer.byteLength(base, "utf8");
    const width = Buffer.byteLength(pad, "utf8");
    const padding = pad.repeat(Math.floor(room / width)) + "x".repeat(room % width);
    return email().replace("Body text", padding);
  };

  test("a message of exactly 10,000,000 bytes is forwarded and one byte more is not", async () => {
    for (const pad of ["x", "\u00e9"]) {
      const atLimit = sized(10_000_000, pad);
      assert.equal(Buffer.byteLength(atLimit, "utf8"), 10_000_000);
      assert.equal((await run(atLimit, receipt())).length, 1, `exactly 10,000,000 bytes of ${pad}`);
      logs.log.length = 0;
      const over = sized(10_000_001, pad);
      assert.equal(Buffer.byteLength(over, "utf8"), 10_000_001);
      assertDroppedQuietly(await run(over, receipt()), "message over 10 MB as stored");
      assert.ok(logs.log.some((l) => l.includes("10000001 bytes; virus PASS, spam PASS, DMARC PASS")), logs.log.join("|"));
      logs.log.length = 0;
    }
    assert.ok(sized(10_000_001, "\u00e9").length < 10_000_000, "the 2-byte case is under the limit in characters");
  });

  test("an oversized message from the S3 client is not forwarded, and a virus FAIL is not even read", async () => {
    const sent = [];
    const clients = { getRawEmail: async () => ({ oversizedBytes: 12_000_000 }), sendRawEmail: async () => sent.push(1) };
    await forwarder.processEvent(event(receipt({ spam: "FAIL" })), clients);
    assertDroppedQuietly(sent, "message over 10 MB as stored");
    assert.ok(logs.log.some((l) => l.includes("(12000000 bytes; virus PASS, spam FAIL, DMARC PASS)")), logs.log.join("|"));
    logs.log.length = 0;
    const reads = [];
    const virus = { getRawEmail: async (key) => reads.push(key), sendRawEmail: async () => sent.push(1) };
    await forwarder.processEvent(event(receipt({ virus: "FAIL" })), virus);
    assert.equal(reads.length, 0, "a virus FAIL is dropped before the message is read");
    assertDroppedQuietly(sent, "virus verdict FAIL");
  });

  test("a fullwidth or ideographic-dot form of our domain is ours", () => {
    assert.ok(own(email({ from: ["x@\uff4d\uff4f\uff43\uff4b-server.com"] }), "GRAY"));
    assert.ok(own(email({ from: ["x@mock-server\u3002com"] }), "GRAY"));
    assert.ok(!own(email({ from: ["x@\uff4d\uff4f\uff43\uff4b-server.com.example.org"] }), "GRAY"));
  });

  test("Q-encoded display names are decoded", () => {
    const parsed = forwarder.parseAddressList("=?iso-8859-1?Q?J=F6rg_M=FCller?= <j@example.org>");
    assert.equal(forwarder.decodeEncodedWords(parsed.addresses[0].rawName), "Jörg Müller");
    assert.equal(parsed.malformed, false);
  });
});

describe("more than one From mailbox", () => {
  test("two From headers, ours second, are not forwarded even with DMARC PASS", async () => {
    const sent = await run(email({ from: ["<a@example.org>", "<ceo@mock-server.com>"] }), receipt());
    assertDroppedQuietly(sent, "more than one From mailbox and one is at our domains");
  });

  test("two mailboxes in one From, one ours, are not forwarded even with DMARC PASS", async () => {
    const sent = await run(email({ from: ["a@example.org, ceo@mock-server.com"] }), receipt());
    assertDroppedQuietly(sent, "more than one From mailbox and one is at our domains");
  });

  test("two From headers, none ours, are tagged and sent with exactly one From", async () => {
    const sent = await run(email({ from: ["<a@example.org>", "<b@example.net>"] }), receipt());
    assert.equal(sent.length, 1);
    assert.equal(subjectOf(sent[0].message), "[SUSPECT] Hello");
    const headerSection = sent[0].message.split("\r\n\r\n")[0];
    assert.equal(headerSection.match(/^From[ \t]*:/gim).length, 1, headerSection);
    assert.match(headerSection, /^Reply-To: <a@example\.org>$/m);
  });

  test("rewriteHeaders keeps only the first From header", () => {
    const raw = email({ from: ["<a@example.org>", "<b@example.net>", "<c@example.com>"] }).replace("From: <c@", "From : <c@");
    const out = forwarder.rewriteHeaders(raw, "id", "noreply@mock-server.com");
    assert.equal(out.split("\r\n\r\n")[0].match(/^From[ \t]*:/gim).length, 1);
  });

  test("the rewritten display name is the first mailbox's name as written, on one line", () => {
    const fromLine = (from) =>
      forwarder.rewriteHeaders(email({ from: [from] }), "id", "noreply@mock-server.com").split("\r\n").find((l) => l.startsWith("From:"));
    assert.equal(fromLine("J. Doe <j@example.org>"), 'From: "J. Doe via mock-server.com" <noreply@mock-server.com>');
    assert.equal(fromLine('"Jo \\"B\\" Doe" <j@example.org>'), 'From: "Jo \\"B\\" Doe via mock-server.com" <noreply@mock-server.com>');
    assert.equal(fromLine("=?UTF-8?Q?J=C3=B6rg?= <j@example.org>"), 'From: "=?UTF-8?Q?J=C3=B6rg?= via mock-server.com" <noreply@mock-server.com>');
    assert.equal(fromLine("j@example.org"), 'From: "j@example.org via mock-server.com" <noreply@mock-server.com>');
    const out = forwarder.rewriteHeaders("From: <a@example.org>\rX-Added: 1\r\nSubject: Hi\r\n\r\nBody\r\n", "id", "noreply@mock-server.com");
    const lines = out.split("\r\n\r\n")[0].split(/\r\n|\r|\n/);
    assert.ok(!lines.some((l) => l.startsWith("X-Added")), JSON.stringify(lines));
  });

  test("SES's parse of From is checked too", async () => {
    const sent = await run(email({ from: ["<a@example.org>"] }), receipt(), "msg0001", ['"CEO" <ceo@mock-server.com>']);
    assertDroppedQuietly(sent, "SES and the forwarder disagree on whether From is one of our domains");
  });

  test("SES's parse given as a string, and a malformed SES parse naming our domain, are checked too", async () => {
    const sent = await run(email({ from: ["<a@example.org>"] }), receipt(), "msg0001", "ceo@mock-server.com");
    assertDroppedQuietly(sent, "SES and the forwarder disagree on whether From is one of our domains");
    logs.log.length = 0;
    const malformed = await run(email({ from: ["<a@example.org>"] }), receipt(), "msg0001", ["<a@example.org> ceo@mock-server.com"]);
    assertDroppedQuietly(malformed, "malformed From mentions one of our domains");
  });

  test("SES's parse agreeing with ours leaves the verdict to DMARC", async () => {
    const sent = await run(email({ from: ['"Info" <info@mock-server.com>'] }), receipt(), "msg0001", ['"Info" <info@mock-server.com>']);
    assert.equal(sent.length, 1);
    const decoded = await run(email({ from: ["=?UTF-8?Q?Doe=2C_John?= <john@mock-server.com>"] }), receipt(), "msg0001", ["Doe, John <john@mock-server.com>"]);
    assert.equal(decoded.length, 1, "SES's decoded display name alone is not a reason to drop");
    const other = await run(email(), receipt(), "msg0001", ['"Alice Example" <alice@example.org>']);
    assert.equal(other.length, 1);
    assert.equal(subjectOf(other[0].message), "Hello");
  });
});

describe("malformed From values", () => {
  test("a malformed From naming our domain is not forwarded", async () => {
    for (const from of ["<a@example.org> ceo@mock-server.com", "ceo@mock-server.com:;", "ceo@MOCK-SERVER.COM <a@example.org>"]) {
      logs.log.length = 0;
      const sent = await run(email({ from: [from] }), receipt());
      assertDroppedQuietly(sent, "malformed From mentions one of our domains");
    }
  });

  test("a malformed From naming only a lookalike of our domain is tagged", () => {
    for (const from of ["<a@example.org> ceo@evilmock-server.com", "ceo@mock-server.com.example.org:;", "<a@example.org> x@mock-server.community"]) {
      const result = forwarder.assessMessage(receipt(), email({ from: [from] }));
      assert.equal(result.action, "tag", from);
    }
  });

  test("a From over 16 KB is not forwarded, however our domain is written", () => {
    const pad = '"' + "A".repeat(17000) + '"';
    const values = [
      "a@example.org, ".repeat(1200) + "b@example.org",
      `${pad} <ceo@mock-server . com>`,
      `${pad} <ceo@mock-server(x).com>`,
      `${pad} <ceo@mock-server.\r\n com>`,
    ];
    for (const from of values) {
      const result = forwarder.assessMessage(receipt(), email({ from: [from] }));
      assert.deepEqual(result, { action: "drop", reasons: ["From longer than 16 KB"] }, from.slice(-30));
    }
    const ses = forwarder.assessMessage(receipt(), email(), { commonFrom: [values[0]] });
    assert.deepEqual(ses.reasons, ["From longer than 16 KB"]);
  });

  test("a 400 KB From is assessed in under a second", () => {
    const raw = email({ from: ["<x@example.org>z".repeat(25000)] });
    const start = process.hrtime.bigint();
    const result = forwarder.assessMessage(receipt(), raw);
    const ms = Number(process.hrtime.bigint() - start) / 1e6;
    assert.equal(result.action, "drop");
    assert.ok(ms < 1000, `took ${ms} ms`);
  });

  const foldedFrom = (repeats) => Array.from({ length: repeats }, () => "a <".repeat(300)).join("\r\n ");

  test("a folded 400 KB From is handled by processEvent in under a second", async () => {
    const raw = email({ from: [foldedFrom(450)] });
    assert.ok(raw.length > 400000);
    const start = process.hrtime.bigint();
    const sent = await run(raw, receipt());
    const ms = Number(process.hrtime.bigint() - start) / 1e6;
    assertDroppedQuietly(sent, "header section over 256 KB");
    assert.ok(ms < 1000, `took ${ms} ms`);
  });

  test("rewriteHeaders on a folded 400 KB From takes under a second and keeps Reply-To within 16 KB", () => {
    const start = process.hrtime.bigint();
    const out = forwarder.rewriteHeaders(email({ from: [foldedFrom(450)] }), "id", "noreply@mock-server.com");
    const ms = Number(process.hrtime.bigint() - start) / 1e6;
    assert.ok(ms < 1000, `took ${ms} ms`);
    const replyTo = out.split("\r\n").find((l) => l.startsWith("Reply-To:"));
    assert.ok(replyTo.length <= "Reply-To: ".length + 16 * 1024, `Reply-To is ${replyTo.length} chars`);
  });

  test("rewriteHeaders time grows linearly with an 'a <' repeated From", () => {
    const fastest = (value) => {
      let best = Infinity;
      for (let i = 0; i < 3; i++) {
        const start = process.hrtime.bigint();
        forwarder.rewriteHeaders(email({ from: [value] }), "id", "noreply@mock-server.com");
        best = Math.min(best, Number(process.hrtime.bigint() - start) / 1e6);
      }
      return best;
    };
    fastest("a <".repeat(600));
    const ratio = fastest("a <".repeat(5000)) / Math.max(fastest("a <".repeat(600)), 0.5);
    assert.ok(ratio < 24, `8x the input took ${ratio.toFixed(1)}x as long`);
  });

  test("more than 8 From values, or 16 KB of them in total, are not forwarded", () => {
    const nine = Array.from({ length: 9 }, (_, i) => `<a${i}@example.org>`);
    assert.deepEqual(forwarder.assessMessage(receipt(), email({ from: nine })).reasons, ["more than 8 From values"]);
    assert.deepEqual(forwarder.assessMessage(receipt(), email(), { commonFrom: nine }).reasons, ["more than 8 From values"]);
    const half = '"' + "A".repeat(9000) + '" <a@example.org>';
    assert.deepEqual(forwarder.assessMessage(receipt(), email({ from: [half, half] })).reasons, ["From longer than 16 KB"]);
    const eight = Array.from({ length: 8 }, (_, i) => `<a${i}@example.org>`);
    assert.equal(forwarder.assessMessage(receipt(), email({ from: eight })).action, "tag");
  });

  test("many long From headers are assessed in under a second", () => {
    const value = "a@" + Array.from({ length: 17 }, () => ".".repeat(900)).join("\r\n ") + "x";
    const raw = email({ from: Array(15).fill(value) });
    const start = process.hrtime.bigint();
    const result = forwarder.assessMessage(receipt(), raw);
    const ms = Number(process.hrtime.bigint() - start) / 1e6;
    assert.equal(result.action, "drop");
    assert.ok(ms < 1000, `took ${ms} ms`);
  });

  test("a run of dots in a domain is parsed in linear time", () => {
    const fastest = (value) => {
      let best = Infinity;
      for (let i = 0; i < 3; i++) {
        const start = process.hrtime.bigint();
        forwarder.parseAddressList(value);
        best = Math.min(best, Number(process.hrtime.bigint() - start) / 1e6);
      }
      return best;
    };
    const dotted = (n) => "a@" + ".".repeat(n) + "x";
    fastest(dotted(2000));
    const ratio = fastest(dotted(16000)) / Math.max(fastest(dotted(2000)), 0.5);
    assert.ok(ratio < 24, `8x the input took ${ratio.toFixed(1)}x as long`);
    assert.equal(forwarder.parseAddressList("a@Example.ORG...").addresses[0].domain, "example.org");
  });

  test("parsing many angle-addrs scales linearly", () => {
    const fastest = (value) => {
      let best = Infinity;
      for (let i = 0; i < 3; i++) {
        const start = process.hrtime.bigint();
        forwarder.parseAddressList(value);
        best = Math.min(best, Number(process.hrtime.bigint() - start) / 1e6);
      }
      return best;
    };
    const small = "<x@example.org>z".repeat(2000);
    const large = "<x@example.org>z".repeat(16000);
    fastest(small);
    const ratio = fastest(large) / Math.max(fastest(small), 0.5);
    assert.ok(ratio < 24, `8x the input took ${ratio.toFixed(1)}x as long`);
  });
});

describe("configuration", () => {
  test("each log metric filter matches exactly the lines it is meant to count", async () => {
    const tf = fs.readFileSync(path.join(__dirname, "../monitoring.tf"), "utf-8");
    const patterns = {};
    for (const block of tf.split(/^resource "aws_cloudwatch_log_metric_filter" /m).slice(1)) {
      const name = /^"([^"]+)"/.exec(block)[1];
      patterns[name] = /^\s*pattern\s*=\s*"\\"([^"\\]+)\\""$/m.exec(block)[1];
    }
    assert.deepEqual(Object.keys(patterns).sort(), ["forwarder_from_disagreement", "forwarder_large_message", "forwarder_not_forwarded"]);

    // A quoted CloudWatch pattern matches lines that contain the phrase
    const lines = { disagreement: [], large: [], otherDrop: [], notDrop: [] };
    const capture = async (key, work) => {
      logs.log.length = 0;
      await work();
      lines[key].push(...logs.log);
    };
    await capture("disagreement", () => run(email({ from: ["<a@example.org>"] }), receipt(), "msg0001", ["ceo@mock-server.com"]));
    await capture("large", () =>
      forwarder.processEvent(event(receipt()), { getRawEmail: async () => ({ oversizedBytes: 10_000_001 }), sendRawEmail: async () => assert.fail("sent") })
    );
    await capture("otherDrop", () => run(email(), receipt({ virus: "FAIL" })));
    await capture("otherDrop", () => run(email({ from: [] }), receipt()));
    await capture("notDrop", () => run(email(), receipt({ spam: "FAIL" })));
    await capture("notDrop", () => run(email(), receipt()));
    const all = Object.values(lines).flat();
    const drops = all.filter((l) => l.startsWith("Not forwarding message "));
    assert.equal(drops.length, 4, all.join("|"));
    assert.ok(all.some((l) => l.startsWith("Tagging message ")) && all.some((l) => l.startsWith("Forwarded message ")));
    const matching = (pattern) => all.filter((l) => l.includes(pattern));
    const dropLine = (key) => lines[key].filter((l) => l.startsWith("Not forwarding message "));

    assert.deepEqual(matching(patterns.forwarder_large_message), dropLine("large"));
    assert.deepEqual(matching(patterns.forwarder_from_disagreement), dropLine("disagreement"));
    assert.deepEqual(matching(patterns.forwarder_not_forwarded), drops, "every drop line and nothing else");
  });

  test("an empty VERIFIED_DOMAINS fails at load", () => {
    const result = spawnSync(process.execPath, ["-e", `require(${JSON.stringify(path.join(__dirname, "../lambda/index.js"))})`], {
      env: { ...process.env, VERIFIED_DOMAINS: " , " },
      encoding: "utf-8",
    });
    assert.notEqual(result.status, 0);
    assert.match(result.stderr, /VERIFIED_DOMAINS is empty/);
  });
});

// Defined twice: each run loads its own forwarder, so a cached S3 client from
// the first cannot answer for the second.
function s3SizeSuite(title) {
  describe(title, () => {
    // Replaces the AWS SDK modules the handler loads on first use; restored after.
    const LIMIT = 10_000_000;
    const RAW = "From: <a@example.org>\r\nSubject: s\r\n\r\nbody\r\n";
    const state = {};
    let realLoad;
    let cachedForwarder;
    let s3Forwarder;
    before(() => {
      realLoad = Module._load;
      const s3 = {
        S3Client: class { async send(cmd) { state.getInput = cmd.input; return state.response(); } },
        GetObjectCommand: class { constructor(input) { this.input = input; } },
      };
      const ses = {
        SESClient: class { async send() { state.sent++; return {}; } },
        SendRawEmailCommand: class { constructor(input) { this.input = input; } },
      };
      Module._load = function (request, ...rest) {
        if (request === "@aws-sdk/client-s3") return s3;
        if (request === "@aws-sdk/client-ses") return ses;
        return realLoad.call(this, request, ...rest);
      };
      // A fresh instance, so its cached AWS clients are these stubs and die with it
      cachedForwarder = require.cache[FORWARDER_PATH];
      delete require.cache[FORWARDER_PATH];
      s3Forwarder = require(FORWARDER_PATH);
    });
    after(() => {
      Module._load = realLoad;
      require.cache[FORWARDER_PATH] = cachedForwarder;
    });
    beforeEach(() => Object.assign(state, { sent: 0, reads: 0, destroyed: 0, getInput: null }));
    const body = (withDestroy = true) => {
      const b = { transformToString: async () => { state.reads++; return RAW; } };
      if (withDestroy) b.destroy = () => { state.destroyed++; };
      return b;
    };

    test("ContentLength over 10 MB: the body is destroyed, not read and not sent", async () => {
      state.response = () => ({ ContentLength: LIMIT + 1, Body: body() });
      await s3Forwarder.handler(event(receipt()));
      assert.deepEqual(state.getInput, { Bucket: "bucket", Key: "incoming/msg0001" });
      assert.equal(state.reads, 0);
      assert.equal(state.destroyed, 1);
      assertDroppedQuietly(Array(state.sent), "message over 10 MB as stored");
      assert.ok(logs.log.some((l) => l.includes(`(${LIMIT + 1} bytes;`)), logs.log.join("|"));
    });

    test("ContentLength of exactly 10 MB, or none, is read and forwarded", async () => {
      for (const [response, id] of [[{ ContentLength: LIMIT }, "msg0042"], [{}, "msg0043"]]) {
        state.response = () => ({ ...response, Body: body() });
        await s3Forwarder.handler(event(receipt(), id));
        assert.deepEqual(state.getInput, { Bucket: "bucket", Key: `incoming/${id}` });
      }
      assert.equal(state.reads, 2);
      assert.equal(state.sent, 2);
    });

    test("a string ContentLength, or a Body without destroy(), is still dropped", async () => {
      state.response = () => ({ ContentLength: String(LIMIT + 1), Body: body() });
      await s3Forwarder.handler(event(receipt()));
      state.response = () => ({ ContentLength: LIMIT * 4, Body: body(false) });
      await s3Forwarder.handler(event(receipt()));
      assert.equal(state.reads, 0);
      assert.equal(state.sent, 0);
    });
  });
}
s3SizeSuite("S3 client size check");
s3SizeSuite("S3 client size check, second fresh forwarder");

describe("S3 client size check clean-up", () => {
  test("the SDK stub and the stubbed forwarder are gone after the suite", () => {
    assert.equal(Module._load, REAL_MODULE_LOAD);
    assert.equal(require.cache[FORWARDER_PATH].exports, forwarder);
  });
});

describe("subject tagging", () => {
  const tagged = (raw) => subjectOf(forwarder.tagSubject(raw));

  test("a plain subject gets the tag", () => {
    assert.equal(tagged(email()), "[SUSPECT] Hello");
  });

  test("an encoded-word subject keeps its encoding", () => {
    const encoded = `=?UTF-8?B?${Buffer.from("Grüße").toString("base64")}?=`;
    const subject = tagged(email({ subject: encoded }));
    assert.equal(subject, `[SUSPECT] ${encoded}`);
    assert.equal(forwarder.decodeEncodedWords(subject), "[SUSPECT] Grüße");
  });

  test("a folded subject keeps its folding", () => {
    const out = forwarder.tagSubject(email({ subject: "=?UTF-8?Q?one?=\r\n =?UTF-8?Q?two?=" }));
    assert.match(out, /^Subject: \[SUSPECT\] =\?UTF-8\?Q\?one\?=\r\n =\?UTF-8\?Q\?two\?=\r\n/m);
  });

  test("a subject that already has the tag is not tagged again", () => {
    assert.equal(tagged(email({ subject: "[SUSPECT] Hello" })), "[SUSPECT] Hello");
    const encoded = `=?UTF-8?B?${Buffer.from("[SUSPECT] Hallo").toString("base64")}?=`;
    assert.equal(tagged(email({ subject: encoded })), encoded);
  });

  test("a message with no subject gets one", () => {
    assert.equal(tagged(email({ subject: null })), "[SUSPECT]");
  });

  test("the body is left alone", () => {
    const out = forwarder.tagSubject(email());
    assert.ok(out.endsWith("\r\n\r\nBody text\r\n"));
  });
});

describe("failure handling", () => {
  test("a failed S3 read still throws so Lambda retries the async invocation", async () => {
    const clients = {
      async getRawEmail() {
        throw new Error("boom");
      },
      async sendRawEmail() {
        assert.fail("must not send");
      },
    };
    await assert.rejects(forwarder.processEvent(event(receipt()), clients), AggregateError);
  });
});
