/**
 * AWS SES Email Forwarder
 *
 * Forwards inbound emails received by SES to one or more destination addresses.
 * Triggered by an SES receipt rule (via Lambda action) after the raw email has
 * been written to S3 (via S3 action).
 *
 * Configuration (environment variables):
 *   MAIL_BUCKET     - S3 bucket where SES stores raw emails
 *   MAIL_KEY_PREFIX - S3 key prefix prepended to the message ID (e.g. "incoming/")
 *   FROM_ADDRESS    - Verified sender address for the rewritten From header
 *   FORWARD_TO      - Comma-separated list of destination email addresses
 *
 * The forwarder rewrites the From header so SES will accept the re-send (SES
 * requires the From address to belong to a verified identity). The original
 * sender is preserved in the Reply-To header and in the display name.
 * Return-Path, Sender, and DKIM-Signature headers are removed because the
 * original DKIM signature is invalid after rewriting From.
 *
 * SES only reports its virus, spam and DMARC results; it does not act on them.
 * The forwarder acts on them (see assessMessage) before anything is rewritten,
 * because every forwarded message goes out signed as one of our domains.
 *
 * Uses only AWS SDK v3 modules bundled in the nodejs24.x Lambda runtime --
 * no external dependencies or node_modules needed.
 */

"use strict";

const { domainToASCII } = require("node:url");

const MAIL_BUCKET = process.env.MAIL_BUCKET;
const MAIL_KEY_PREFIX = process.env.MAIL_KEY_PREFIX || "";
const FROM_ADDRESS = process.env.FROM_ADDRESS;
const FROM_LOCAL_PART = process.env.FROM_LOCAL_PART || "noreply";
const VERIFIED_DOMAINS = (process.env.VERIFIED_DOMAINS || "")
  .split(",")
  .map((s) => s.trim().toLowerCase())
  .filter(Boolean);
// Fail at load rather than open: with no domains the own-domain checks below
// would pass every forged From. A failed init fails each invocation, which
// raises the Errors metric (alarmed when enable_monitoring = true); the
// original stays in S3.
if (VERIFIED_DOMAINS.length === 0) {
  throw new Error("VERIFIED_DOMAINS is empty; refusing to forward without our own domains to check");
}

/**
 * Pick the From address to rewrite to, based on the domain the mail ARRIVED at.
 *
 * ⚠️  WHY THIS IS NOT JUST FROM_ADDRESS. This stack is a catch-all for more than
 *     one domain. With a single fixed sender, mail to an address at the second
 *     domain arrives appearing to come from the FIRST one — which reads as a
 *     misdirection to anyone who looks, and is exactly wrong for a published
 *     contact address.
 * ⚠️  SES REFUSES A SEND FROM AN UNVERIFIED IDENTITY, so the recipient's domain is
 *     checked against VERIFIED_DOMAINS before it is used. Anything unrecognised —
 *     including the case where SES gives us no recipients at all — falls back to
 *     FROM_ADDRESS rather than constructing an address SES will reject. Failing
 *     over to a working sender beats failing the forward.
 */
function senderFor(recipients) {
  for (const r of recipients || []) {
    const at = String(r).lastIndexOf("@");
    if (at === -1) continue;
    const domain = String(r).slice(at + 1).toLowerCase();
    if (VERIFIED_DOMAINS.includes(domain)) {
      return `${FROM_LOCAL_PART}@${domain}`;
    }
  }
  return FROM_ADDRESS;
}
const FORWARD_TO = (process.env.FORWARD_TO || "").split(",").map((s) => s.trim()).filter(Boolean);

const SUSPECT_TAG = "[SUSPECT]";
// From values longer than this in total, or more of them than this, are not
// parsed, and the message is dropped. No real From comes close.
const MAX_FROM_LENGTH = 16 * 1024;
const MAX_FROM_VALUES = 8;
// Bounds on the header section, checked before it is parsed.
const MAX_HEADER_BYTES = 256 * 1024;
const MAX_HEADER_LINES = 4000;
// SES SendRawEmail's documented limit is "10 MB"; the decimal reading is the
// lower one, so nothing that could exceed it is attempted.
const MAX_MESSAGE_BYTES = 10_000_000;

// The SDK is loaded on first use so the pure functions below can be tested
// without it; the Lambda runtime provides it.
let awsClients;
function defaultClients() {
  if (!awsClients) {
    const { S3Client, GetObjectCommand } = require("@aws-sdk/client-s3");
    const { SESClient, SendRawEmailCommand } = require("@aws-sdk/client-ses");
    const s3 = new S3Client();
    const ses = new SESClient();
    awsClients = {
      async getRawEmail(key) {
        const response = await s3.send(
          new GetObjectCommand({ Bucket: MAIL_BUCKET, Key: key })
        );
        if (response.ContentLength > MAX_MESSAGE_BYTES) {
          response.Body.destroy?.();
          return { oversizedBytes: Number(response.ContentLength) }; // not read into memory
        }
        return response.Body.transformToString("utf-8");
      },
      sendRawEmail(destinations, data) {
        return ses.send(
          new SendRawEmailCommand({
            Destinations: destinations,
            RawMessage: { Data: data },
          })
        );
      },
    };
  }
  return awsClients;
}

exports.handler = async (event) => processEvent(event, defaultClients());

async function processEvent(event, clients) {
  const errors = [];
  let forwarded = 0;

  for (const record of event.Records) {
    const messageId = record.ses.mail.messageId;
    const s3Key = `${MAIL_KEY_PREFIX}${messageId}`;

    try {
      console.log(`Processing message ${messageId}`);
      const receipt = record.ses.receipt;
      if (receipt?.virusVerdict?.status === "FAIL") {
        console.log(`Not forwarding message ${messageId}: virus verdict FAIL`);
        continue;
      }

      // 1. Read the raw MIME email from S3. The stored size stands in for the
      // size as it would be sent: the rewrite changes it by a few hundred bytes.
      const rawEmail = await clients.getRawEmail(s3Key);
      const bytes = typeof rawEmail === "string" ? Buffer.byteLength(rawEmail, "utf8") : rawEmail?.oversizedBytes;
      if (bytes > MAX_MESSAGE_BYTES) {
        console.log(
          `Not forwarding message ${messageId}: message over 10 MB as stored (${bytes} bytes; ` +
            `virus ${receipt?.virusVerdict?.status || "missing"}, spam ${receipt?.spamVerdict?.status || "missing"}, ` +
            `DMARC ${receipt?.dmarcVerdict?.status || "missing"})`
        );
        continue;
      }

      // 2. Act on the SES verdicts, on the original headers. A drop is not an
      // error: the original stays in S3, nothing is bounced, and only the
      // message id and reason are logged.
      const assessment = assessMessage(receipt, rawEmail, {
        commonFrom: record.ses.mail.commonHeaders?.from,
      });
      if (assessment.action === "drop") {
        console.log(`Not forwarding message ${messageId}: ${assessment.reasons.join(", ")}`);
        continue;
      }
      let message = rawEmail;
      if (assessment.action === "tag") {
        console.log(`Tagging message ${messageId} as suspect: ${assessment.reasons.join(", ")}`);
        message = tagSubject(rawEmail);
      }

      // 3. Rewrite headers for forwarding
      // SES reports every address this message was accepted for; the first one
      // belonging to a domain we verify decides the From we rewrite to.
      const fromAddress = senderFor(record.ses.receipt?.recipients);
      const rewrittenEmail = rewriteHeaders(message, messageId, fromAddress);

      // 4. Send the rewritten email via SES
      await clients.sendRawEmail(FORWARD_TO, Buffer.from(rewrittenEmail, "utf-8"));

      console.log(`Forwarded message ${messageId} to ${FORWARD_TO.join(", ")}`);
      forwarded++;
    } catch (error) {
      console.error(
        `Failed to forward message ${messageId} (S3 key: ${s3Key}):`,
        error
      );
      errors.push(error);
    }
  }

  if (errors.length > 0) {
    // SES invokes this function asynchronously ("Event"), so throwing makes AWS
    // replay the WHOLE event on retry. Only throw when nothing was forwarded —
    // a retry is then safe and recovers from transient S3/SES failures (this is
    // the realistic case: SES delivers one record per invocation). When a
    // multi-record batch partially succeeded, do NOT throw: replaying would
    // re-forward the already-sent messages (duplicate delivery). The alarm
    // watches the Lambda Errors metric, which a returned invocation does not
    // raise, so a partial failure shows only in this log line.
    if (forwarded === 0) {
      throw new AggregateError(
        errors,
        `Failed to forward all ${event.Records.length} message(s)`
      );
    }
    console.error(
      `Partial failure: forwarded ${forwarded}, failed ${errors.length} of ` +
        `${event.Records.length} message(s); not retrying to avoid duplicate sends`
    );
  }
}

/**
 * Decide what to do with a message from the SES receipt verdicts and the
 * domains of its From addresses. Returns { action, reasons } where action is
 * "drop", "tag" or "forward". Rules, first match wins:
 *
 * - virus FAIL                                  -> drop
 * - no header/body boundary                     -> drop
 * - a header section over MAX_HEADER_BYTES or
 *   MAX_HEADER_LINES, a bare CR or other line
 *   separator, a line with no
 *   colon, or a name that is not printable ASCII -> drop
 * - no From header                              -> drop
 * - From values over MAX_FROM_LENGTH in total,
 *   or more than MAX_FROM_VALUES of them        -> drop
 * - a malformed or address-less From whose text
 *   names one of our domains as a whole label   -> drop
 * - more than one From mailbox, one of ours     -> drop
 * - SES's parse of From (commonFrom) and ours
 *   disagree on whether it is one of ours       -> drop
 * - a From address at one of our domains (or a
 *   subdomain) and DMARC is anything but PASS  -> drop
 * - spam FAIL, DMARC FAIL, a virus scan that is
 *   not PASS, a From with no usable address, a
 *   malformed From or more than one From header -> tag the subject
 * - otherwise                                   -> forward unchanged
 *
 * Only the address's domain is compared, never the display name.
 */
function assessMessage(receipt, rawEmail, { commonFrom, verifiedDomains = VERIFIED_DOMAINS } = {}) {
  const virus = receipt?.virusVerdict?.status;
  const spam = receipt?.spamVerdict?.status;
  const dmarc = receipt?.dmarcVerdict?.status;
  const drop = (reason) => ({ action: "drop", reasons: [reason] });

  if (virus === "FAIL") return drop("virus verdict FAIL");
  const split = splitHeaders(rawEmail);
  if (!split.hasBoundary) return drop("no header/body boundary");
  const problem = headerSectionProblem(split.headerSection);
  if (problem) return drop(problem);

  const from = fromAddresses(parseHeaders(split.headerSection), verifiedDomains);
  if (from.headerCount === 0) return drop("no From header");
  const sesValues = typeof commonFrom === "string" ? [commonFrom] : commonFrom;
  const ses = Array.isArray(sesValues) ? parseFromValues(sesValues, verifiedDomains) : null;
  if (from.tooMany || ses?.tooMany) return drop(`more than ${MAX_FROM_VALUES} From values`);
  if (from.oversized || ses?.oversized) return drop("From longer than 16 KB");
  const headerOwn = from.addresses.some((a) => isOwnDomain(a.domain, verifiedDomains));
  const sesOwn = ses !== null && ses.addresses.some((a) => isOwnDomain(a.domain, verifiedDomains));
  // SES may decode a display name into text that no longer parses cleanly; that
  // is only suspect when no address of ours was read from it.
  if (from.malformedMentionsOwn || (ses?.malformedMentionsOwn && !sesOwn)) {
    return drop("malformed From mentions one of our domains");
  }
  const ownDomainFrom = headerOwn || sesOwn;
  const mailboxes = Math.max(from.addresses.length, ses ? ses.addresses.length : 0);

  if (ownDomainFrom && mailboxes > 1) return drop("more than one From mailbox and one is at our domains");
  if (ses !== null && headerOwn !== sesOwn) return drop("SES and the forwarder disagree on whether From is one of our domains");
  if (ownDomainFrom && dmarc !== "PASS") {
    return drop(`From is one of our domains and DMARC verdict is ${dmarc || "missing"}`);
  }

  const reasons = [];
  if (spam === "FAIL") reasons.push("spam verdict FAIL");
  if (dmarc === "FAIL") reasons.push("DMARC verdict FAIL");
  if (virus !== "PASS") reasons.push(`virus verdict ${virus || "missing"}`);
  if (from.addresses.length === 0) reasons.push("no From address");
  else if (from.malformed) reasons.push("malformed From header");
  if (from.headerCount > 1) reasons.push("more than one From header");
  if (reasons.length > 0) return { action: "tag", reasons };

  return { action: "forward", reasons: [] };
}

/** Lower case, IDNA (punycode) form, so fullwidth or other Unicode forms compare equal. */
function asciiDomain(domain) {
  const lower = domain.toLowerCase();
  return domainToASCII(lower) || lower;
}

function isOwnDomain(domain, verifiedDomains) {
  if (!domain) return false;
  const d = asciiDomain(domain);
  return verifiedDomains.some((v) => {
    const own = asciiDomain(v);
    return d === own || d.endsWith(`.${own}`);
  });
}

/**
 * True if text contains one of our domains as whole labels: not preceded by a
 * label character, and not followed by one or by a further ".label". Used only
 * on From values the parser could not read.
 */
function mentionsOwnDomain(text, verifiedDomains) {
  const normalised = text.normalize("NFKC").replace(/[\u3002\uff0e\uff61]/g, ".");
  const alternatives = verifiedDomains
    .map((d) => asciiDomain(d).replace(/[.*+?^${}()|[\]\\]/g, "\\$&"))
    .join("|");
  return new RegExp(`(?<![\\p{L}\\p{N}-])(?:${alternatives})(?![\\p{L}\\p{N}-])(?!\\.[\\p{L}\\p{N}-])`, "iu").test(normalised);
}

/**
 * Parse From values (unfolded header values, or SES's commonHeaders.from) into
 * { addresses, malformed, malformedMentionsOwn, oversized, tooMany }. Nothing
 * is parsed when there are more than MAX_FROM_VALUES values (tooMany) or they
 * total more than MAX_FROM_LENGTH (oversized), which bounds the work per message.
 */
function parseFromValues(values, verifiedDomains) {
  const addresses = [];
  let malformed = false;
  let malformedMentionsOwn = false;
  const strings = values.filter((v) => typeof v === "string");
  const total = strings.reduce((sum, v) => sum + v.length, 0);
  if (strings.length > MAX_FROM_VALUES || total > MAX_FROM_LENGTH) {
    return { addresses, malformed, malformedMentionsOwn, oversized: total > MAX_FROM_LENGTH, tooMany: strings.length > MAX_FROM_VALUES };
  }
  for (const value of strings) {
    const parsed = parseAddressList(value);
    addresses.push(...parsed.addresses);
    malformed = malformed || parsed.malformed;
    if ((parsed.malformed || parsed.addresses.length === 0) && mentionsOwnDomain(value, verifiedDomains)) {
      malformedMentionsOwn = true;
    }
  }
  return { addresses, malformed, malformedMentionsOwn, oversized: false, tooMany: false };
}

/**
 * Return parseFromValues's result plus headerCount for every
 * From header of the message, where each address is { rawName, address, domain }
 * and domain is lower case without a trailing dot.
 */
function fromAddresses(headers, verifiedDomains) {
  const values = headers
    .filter((h) => h.name.toLowerCase() === "from")
    .map(headerValue);
  return { ...parseFromValues(values, verifiedDomains), headerCount: values.length };
}

/**
 * Return why a header section (CRLF line endings) cannot be trusted, or null.
 * Mail software differs on bare CRs, lines without a colon and odd names, so
 * any of them could hide a header from these checks.
 */
// Characters some software treats as a line break: CR (bare, after the CRLF
// split), VT, FF, FS/GS/RS, NEL, LINE SEPARATOR and PARAGRAPH SEPARATOR.
const LINE_SEPARATORS = /[\r\v\f\x1c-\x1e\x85\u2028\u2029]/;

function headerSectionProblem(headerSection) {
  if (headerSection.length > MAX_HEADER_BYTES) return "header section over 256 KB";
  const lines = headerSection.split("\r\n");
  if (lines.length > MAX_HEADER_LINES) return `more than ${MAX_HEADER_LINES} header lines`;
  for (let i = 0; i < lines.length; i++) {
    const line = lines[i];
    if (LINE_SEPARATORS.test(line)) return "bare CR or line separator in headers";
    if (i > 0 && (line[0] === " " || line[0] === "\t")) continue; // folded
    const colon = line.indexOf(":");
    if (colon === -1) return "header line without a colon";
    // RFC 5322 field name: printable ASCII except colon; WSP before the colon is obsolete syntax
    if (!/^[\x21-\x39\x3b-\x7e]+[ \t]*$/.test(line.substring(0, colon))) {
      return "header name not printable ASCII";
    }
  }
  return null;
}

/**
 * Split a message at its first blank line into { headerSection, rest,
 * hasBoundary }, with CRLF line endings in headerSection. With no blank line
 * the whole message is headerSection. rest (the blank line and body) is not
 * copied or normalised here; rewriteHeaders does that later.
 */
function splitHeaders(rawEmail) {
  const blankLine = /\r?\n\r?\n/.exec(rawEmail);
  const end = blankLine ? blankLine.index : rawEmail.length;
  return {
    headerSection: rawEmail.substring(0, end).replace(/\r?\n/g, "\r\n"),
    rest: rawEmail.substring(end),
    hasBoundary: blankLine !== null,
  };
}

/** The unfolded value of a header (after "Name:"), trimmed. */
function headerValue(header) {
  const unfolded = header.raw.replace(/\r\n[ \t]+/g, " ");
  const colonIndex = unfolded.indexOf(":");
  return colonIndex > 0 ? unfolded.substring(colonIndex + 1).trim() : "";
}

const ADDRESS_SPECIALS = new Set(["<", ">", "@", ",", ";", ":", "."]);

/**
 * Split an RFC 5322 header value into tokens: atoms, quoted strings, domain
 * literals and the specials above. Comments and whitespace are dropped, as
 * RFC 5322 allows them between the parts of an address.
 */
function tokenizeAddressList(value) {
  const tokens = [];
  let malformed = false;
  let i = 0;
  let space = false;
  const push = (token) => {
    token.space = space;
    space = false;
    tokens.push(token);
  };
  while (i < value.length) {
    const c = value[i];
    if (c === " " || c === "\t" || c === "\r" || c === "\n") {
      space = true;
      i++;
    } else if (c === "(") {
      space = true;
      let depth = 1;
      i++;
      while (i < value.length && depth > 0) {
        if (value[i] === "\\") i++;
        else if (value[i] === "(") depth++;
        else if (value[i] === ")") depth--;
        i++;
      }
      if (depth > 0) malformed = true;
    } else if (c === '"') {
      let text = "";
      let closed = false;
      i++;
      while (i < value.length) {
        if (value[i] === "\\" && i + 1 < value.length) {
          text += value[i + 1];
          i += 2;
        } else if (value[i] === '"') {
          closed = true;
          i++;
          break;
        } else {
          text += value[i++];
        }
      }
      if (!closed) malformed = true;
      push({ type: "quoted", text });
    } else if (c === "[") {
      const end = value.indexOf("]", i);
      if (end === -1) malformed = true;
      const stop = end === -1 ? value.length : end + 1;
      push({ type: "literal", text: value.substring(i, stop) });
      i = stop;
    } else if (ADDRESS_SPECIALS.has(c)) {
      push({ type: c, text: c });
      i++;
    } else {
      const start = i;
      while (i < value.length && !/[ \t\r\n("[<>@,;:.]/.test(value[i])) i++;
      push({ type: "atom", text: value.substring(start, i) });
    }
  }
  return { tokens, malformed };
}

/**
 * Parse an RFC 5322 address-list (mailboxes, name-addrs and groups) into
 * { addresses, malformed }. Anything outside the grammar sets malformed rather
 * than throwing; every angle-bracketed address found is still returned.
 */
function parseAddressList(value) {
  const { tokens, malformed: tokenMalformed } = tokenizeAddressList(value);
  const addresses = [];
  let malformed = tokenMalformed;
  let segment = [];
  let segmentHasAngle = false;
  let segmentHasAt = false;
  let angle = null;

  const addAddress = (specTokens, nameTokens) => {
    const spec = addrSpec(specTokens);
    malformed = malformed || spec.malformed;
    if (spec.domain) {
      const rawName = nameTokens.map((t, i) => (i > 0 && t.space ? ` ${t.text}` : t.text)).join("");
      addresses.push({ rawName, address: spec.address, domain: spec.domain });
    }
  };
  const endSegment = () => {
    if (!segmentHasAngle && segment.length > 0) addAddress(segment, []);
    segment = [];
    segmentHasAngle = false;
    segmentHasAt = false;
  };

  for (const t of tokens) {
    if (angle !== null) {
      if (t.type === ">") {
        if (segmentHasAt) malformed = true;
        addAddress(angle, segment);
        // Anything after the angle-addr is malformed (below); dropping it here
        // keeps a long run of addresses linear.
        segment = [];
        segmentHasAt = false;
        segmentHasAngle = true;
        angle = null;
      } else if (t.type === "<") {
        malformed = true;
        angle = [];
      } else {
        angle.push(t);
      }
    } else if (t.type === "<") {
      if (segmentHasAngle) malformed = true;
      angle = [];
    } else if (t.type === "," || t.type === ";") {
      endSegment();
    } else if (t.type === ":") {
      // group display name; the group's mailboxes follow
      if (segmentHasAngle || segmentHasAt) malformed = true;
      segment = [];
      segmentHasAngle = false;
      segmentHasAt = false;
    } else if (t.type === ">") {
      malformed = true;
    } else {
      if (segmentHasAngle) malformed = true;
      if (t.type === "@") segmentHasAt = true;
      segment.push(t);
    }
  }
  if (angle !== null) {
    malformed = true;
    addAddress(angle, segment);
    segmentHasAngle = true;
  }
  endSegment();
  return { addresses, malformed };
}

/**
 * Turn the tokens of an addr-spec (optionally with an obsolete source route
 * "@relay:") into { address, domain, malformed }.
 */
function addrSpec(tokens) {
  const routeEnd = tokens.map((t) => t.type).lastIndexOf(":");
  const spec = routeEnd === -1 ? tokens : tokens.slice(routeEnd + 1);
  const at = spec.map((t) => t.type).lastIndexOf("@");
  if (at === -1) return { address: "", domain: "", malformed: true };

  const localTokens = spec.slice(0, at);
  const domainTokens = spec.slice(at + 1);
  let malformed = localTokens.length === 0 || spec.filter((t) => t.type === "@").length > 1;

  const isDotAtom =
    domainTokens.length > 0 &&
    domainTokens.every((t, i) => (i % 2 === 0 ? t.type === "atom" : t.type === "."));
  const isLiteral = domainTokens.length === 1 && domainTokens[0].type === "literal";
  if (!isDotAtom && !isLiteral) malformed = true;

  const domain = trimTrailingDots(domainTokens.map((t) => t.text).join("").toLowerCase());
  if (!isLiteral && !/^[\p{L}\p{N}-]+(\.[\p{L}\p{N}-]+)*$/u.test(domain)) malformed = true;

  const local = localTokens.map((t) => (t.type === "quoted" ? `"${t.text}"` : t.text)).join("");
  return { address: `${local}@${domain}`, domain, malformed };
}

/** Remove trailing dots; a loop, because /\.+$/ is quadratic on a run of dots. */
function trimTrailingDots(text) {
  let end = text.length;
  while (end > 0 && text[end - 1] === ".") end--;
  return text.substring(0, end);
}

/**
 * Decode RFC 2047 encoded words (=?charset?B|Q?text?=). Whitespace between two
 * adjacent encoded words is dropped, as RFC 2047 requires. A word that cannot
 * be decoded is left as it is.
 */
function decodeEncodedWords(text) {
  const word = /=\?([^?\s]+)\?([BbQq])\?([^?\s]*)\?=/g;
  return text
    .replace(/(=\?[^?\s]+\?[BbQq]\?[^?\s]*\?=)\s+(?==\?[^?\s]+\?[BbQq]\?[^?\s]*\?=)/g, "$1")
    .replace(word, (match, charset, encoding, encoded) => {
      try {
        const bytes =
          encoding.toUpperCase() === "B"
            ? Buffer.from(encoded, "base64")
            : Buffer.from(
                encoded
                  .replace(/_/g, " ")
                  .replace(/=([0-9A-Fa-f]{2})/g, (_, hex) => String.fromCharCode(parseInt(hex, 16))),
                "latin1"
              );
        return new TextDecoder(charset.split("*", 1)[0]).decode(bytes);
      } catch (e) {
        return match;
      }
    });
}

/**
 * Prefix every Subject header with SUSPECT_TAG, or add a Subject if there is
 * none. The tag goes in front of the existing value as plain text separated by
 * a space, which leaves encoded words and folding intact. A subject that
 * already starts with the tag (after decoding) is left alone.
 */
function tagSubject(rawEmail) {
  const { headerSection, rest } = splitHeaders(rawEmail);
  const headers = parseHeaders(headerSection);
  let hasSubject = false;
  for (const h of headers) {
    if (h.name.toLowerCase() !== "subject") continue;
    hasSubject = true;
    const decoded = decodeEncodedWords(headerValue(h));
    if (decoded.toUpperCase().startsWith(SUSPECT_TAG)) continue;
    h.raw = h.raw.replace(/^([^:]*):[ \t]*/, `$1: ${SUSPECT_TAG} `);
  }
  if (!hasSubject) headers.push({ name: "Subject", raw: `Subject: ${SUSPECT_TAG}` });

  return headers.map((h) => h.raw).join("\r\n") + rest;
}

/**
 * Rewrite email headers so SES will accept the re-send.
 *
 * - Extracts the original From value and uses it as Reply-To and in the display
 *   name of the new From header.
 * - Removes Return-Path, Sender, and DKIM-Signature headers (the original DKIM
 *   signature is invalid after rewriting From, and Return-Path/Sender would
 *   confuse receiving mail servers).
 *
 * MIME emails use CRLF line endings. Header values can be "folded" across
 * multiple lines: a continuation line starts with whitespace (space or tab).
 * We handle this by processing line-by-line and treating continuation lines
 * as part of the preceding header.
 */
function rewriteHeaders(rawEmail, messageId, fromAddress = FROM_ADDRESS) {
  // Split headers from body. The boundary is the first blank line (CRLF CRLF).
  // Some emails may use bare LF; normalise to CRLF first.
  const normalized = rawEmail.replace(/\r?\n/g, "\r\n");
  const headerBodySeparator = "\r\n\r\n";
  const separatorIndex = normalized.indexOf(headerBodySeparator);

  if (separatorIndex === -1) {
    // assessMessage drops these first; never send one with its From unrewritten
    throw new Error("Could not find header/body boundary");
  }

  const headerSection = normalized.substring(0, separatorIndex);
  const body = normalized.substring(separatorIndex); // includes the leading CRLF CRLF

  // Parse headers into an ordered list of { name, raw } objects.
  // "raw" is the full original text including the header name and any folded lines.
  const headers = parseHeaders(headerSection);

  // The original From value, for Reply-To and the display name. assessMessage
  // drops longer values; the cap and the CR/LF replacement keep this one line.
  const originalFrom = extractHeaderValue(headers, "from")
    .slice(0, MAX_FROM_LENGTH)
    .replace(/[\r\n]/g, " ");

  // Remove headers that would break forwarding
  const headersToRemove = new Set(["return-path", "sender", "dkim-signature"]);

  // Also remove any existing Reply-To -- we will add our own
  headersToRemove.add("reply-to");

  // Keep only the first From, so exactly one From header is sent
  const firstFrom = headers.find((h) => h.name.toLowerCase() === "from");
  const filteredHeaders = headers.filter((h) => {
    const name = h.name.toLowerCase();
    return !headersToRemove.has(name) && (name !== "from" || h === firstFrom);
  });

  // Rewrite From header
  let hasFromHeader = false;
  for (const h of filteredHeaders) {
    if (h.name.toLowerCase() === "from") {
      hasFromHeader = true;
      // The first mailbox's display name as written (encoded words stay
      // encoded, so the header stays ASCII); otherwise the full original value.
      const displayName = parseAddressList(originalFrom).addresses[0]?.rawName || "";
      const label = displayName
        ? `${displayName} via ${getDomain(fromAddress)}`
        : originalFrom
          ? `${originalFrom} via ${getDomain(fromAddress)}`
          : `Unknown Sender via ${getDomain(fromAddress)}`;

      // Quote the display name and set our verified address
      h.raw = `From: "${escapeQuotes(label)}" <${fromAddress}>`;
      break;
    }
  }

  if (!hasFromHeader) {
    console.warn(
      "Message has no From header after rewrite; SES will likely reject it" +
        ` (message id: ${messageId || "unknown"})`
    );
  }

  // Add Reply-To with the original sender so recipients can reply directly
  if (originalFrom) {
    // Insert Reply-To right after the From header for readability
    const fromIndex = filteredHeaders.findIndex(
      (h) => h.name.toLowerCase() === "from"
    );
    const replyToHeader = {
      name: "Reply-To",
      raw: `Reply-To: ${originalFrom}`,
    };
    filteredHeaders.splice(fromIndex + 1, 0, replyToHeader);
  }

  // Reconstruct the email
  const newHeaderSection = filteredHeaders.map((h) => h.raw).join("\r\n");
  return newHeaderSection + body;
}

/**
 * Parse a header section string into an ordered list of header objects.
 * Handles folded (multi-line) headers correctly.
 */
function parseHeaders(headerSection) {
  const headers = [];
  const lines = headerSection.split("\r\n");

  for (const line of lines) {
    if (line.length === 0) continue;

    // Continuation line (starts with whitespace) -- append to previous header
    if (/^[ \t]/.test(line) && headers.length > 0) {
      headers[headers.length - 1].raw += "\r\n" + line;
    } else {
      // New header -- extract the name (everything before the first colon)
      const colonIndex = line.indexOf(":");
      // trimEnd: the obsolete syntax allows whitespace before the colon
      const name = colonIndex > 0 ? line.substring(0, colonIndex).trimEnd() : line;
      headers.push({ name, raw: line });
    }
  }

  return headers;
}

/**
 * Extract the unfolded value of the first header matching the given name
 * (case-insensitive). Returns the value part only (after "Name: ").
 */
function extractHeaderValue(headers, name) {
  const lowerName = name.toLowerCase();
  for (const h of headers) {
    if (h.name.toLowerCase() === lowerName) return headerValue(h);
  }
  return "";
}

/**
 * Extract the domain part from an email address.
 */
function getDomain(email) {
  const atIndex = email.lastIndexOf("@");
  return atIndex > 0 ? email.substring(atIndex + 1) : email;
}

/**
 * Escape double quotes inside a display name for use in a quoted string.
 */
function escapeQuotes(str) {
  return str.replace(/\\/g, "\\\\").replace(/"/g, '\\"');
}

exports.processEvent = processEvent;
exports.assessMessage = assessMessage;
exports.parseAddressList = parseAddressList;
exports.decodeEncodedWords = decodeEncodedWords;
exports.tagSubject = tagSubject;
exports.rewriteHeaders = rewriteHeaders;
