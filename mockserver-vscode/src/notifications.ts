// Notifications that may quote text MockServer (or traffic through it) sent back.
// VS Code turns `[label](https:…|command:…|file:…)` in a notification into a link and
// opens it with commands allowed, so such text is shown only through these helpers.

import * as vscode from "vscode";
import { maskCredentialHeaders } from "./credentialMask";

/** Longest text a notification shows; the full text goes to the MockServer output channel. */
export const MAX_NOTIFICATION_LENGTH = 500;
/** Longest text written to the output channel for one notification. */
export const MAX_DETAIL_LENGTH = 64 * 1024;

const SHOW_DETAILS = "Show details";

let output: vscode.OutputChannel | undefined;

/** Set the output channel that receives the full text of each notification. */
export function setNotificationOutput(channel: vscode.OutputChannel): void {
    output = channel;
}

/** [text] with link syntax broken, so VS Code shows it as plain text. */
export function neutraliseLinks(text: string): string {
    return text.replace(/\]\(/g, "] (").replace(/command:/gi, (m) => `${m.slice(0, -1)} :`);
}

/** The text a notification shows for [text]: links broken and cut to {@link MAX_NOTIFICATION_LENGTH}. */
export function plainNotificationText(text: string): string {
    const plain = neutraliseLinks(text);
    if (plain.length <= MAX_NOTIFICATION_LENGTH) {
        return plain;
    }
    return cut(plain, MAX_NOTIFICATION_LENGTH) + "… (truncated, see the MockServer output for the full text)";
}

/**
 * The text written to the output channel: credential-named header values masked, cut to
 * {@link MAX_DETAIL_LENGTH}. Never throws; if masking fails, no text is written.
 */
export function notificationDetail(text: string): string {
    let masked: string;
    try {
        masked = maskCredentialHeaders(cut(text, 2 * MAX_DETAIL_LENGTH));
    } catch {
        return `(${text.length} characters not shown: they could not be checked for credentials)`;
    }
    if (text.length <= MAX_DETAIL_LENGTH && masked.length <= MAX_DETAIL_LENGTH) {
        return masked;
    }
    const kept = cut(masked, MAX_DETAIL_LENGTH);
    return `${kept}… (${Math.max(text.length - kept.length, 0)} more characters not shown)`;
}

/** Shows [text] as plain text; [detail], when given, is the fuller text for the output channel. */
export function showServerError(text: string, detail: string = text): void {
    show("error", text, detail);
}

export function showServerWarning(text: string, detail: string = text): void {
    show("warning", text, detail);
}

export function showServerInfo(text: string, detail: string = text): void {
    show("info", text, detail);
}

function show(kind: "error" | "warning" | "info", text: string, detail: string): void {
    const display = plainNotificationText(text);
    output?.appendLine(`[${kind}] ${notificationDetail(detail)}`);
    const offerDetails = output !== undefined && (kind !== "info" || detail !== text || text.length > MAX_NOTIFICATION_LENGTH);
    const items = offerDetails ? [SHOW_DETAILS] : [];
    const shown =
        kind === "error"
            ? vscode.window.showErrorMessage(display, ...items)
            : kind === "warning"
              ? vscode.window.showWarningMessage(display, ...items)
              : vscode.window.showInformationMessage(display, ...items);
    Promise.resolve(shown).then(
        (choice) => {
            if (choice === SHOW_DETAILS) {
                output?.show(true);
            }
        },
        () => undefined
    );
}

function cut(text: string, max: number): string {
    if (text.length <= max) {
        return text;
    }
    const end = /[\uD800-\uDBFF]/.test(text.charAt(max - 1)) ? max - 1 : max;
    return text.substring(0, end);
}
