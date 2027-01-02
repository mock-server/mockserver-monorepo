import { useState, useCallback, useEffect } from 'react';
import Box from '@mui/material/Box';
import Paper from '@mui/material/Paper';
import Typography from '@mui/material/Typography';
import Button from '@mui/material/Button';
import Alert from '@mui/material/Alert';
import Snackbar from '@mui/material/Snackbar';
import Divider from '@mui/material/Divider';
import type { ProviderName } from '../lib/expectationFromCapture';
import type {
  ConversationDraft,
  IsolationConfig,
  TurnDraft,
} from '../lib/conversationCodegen';
import {
  conversationToMcpArgs,
  draftFromScenarioExpectations,
  listConversationScenarios,
  hasRangeErrors,
} from '../lib/conversationCodegen';
import { callMcpTool, buildBaseUrl } from '../lib/mcpClient';
import { errorMessage, serverError } from '../lib/serverError';
import ErrorAlert from './ErrorAlert';
import { useDashboardStore } from '../store';
import { loadWholeExpectation } from '../lib/fullExpectation';
import type { JsonListItem } from '../types';
import ConversationWizardStep1 from './ConversationWizardStep1';
import ConversationWizardStep2 from './ConversationWizardStep2';
import ConversationWizardStep3 from './ConversationWizardStep3';
import { monospaceFontFamily } from '../theme';

function emptyDraft(): ConversationDraft {
  return {
    provider: 'ANTHROPIC',
    path: '/v1/messages',
    model: '',
    turns: [
      {
        predicates: { turnIndex: 0 },
        response: { text: '', toolCalls: [], stopReason: '', streaming: false },
      },
    ],
  };
}

export interface LlmConversationFormProps {
  connectionParams: { host: string; port: string; secure: boolean };
  /** When provided, the form pre-loads this scenario for editing. Pass the
   *  scenarioName via a `key` prop on the parent so React remounts when
   *  switching scenarios — this avoids needing a useEffect dance. */
  initialScenarioName?: string;
}


/**
 * Every expectation id belonging to `scenarioName`, read from the server's own
 * authoritative expectation list rather than the dashboard's capped page.
 */
function idsForScenario(all: unknown[], scenarioName: string): string[] {
  const ids: string[] = [];
  for (const e of all) {
    if (typeof e !== 'object' || e === null) continue;
    const rec = e as Record<string, unknown>;
    if (rec['scenarioName'] === scenarioName && typeof rec['id'] === 'string') {
      ids.push(rec['id']);
    }
  }
  return ids;
}

/**
 * Loads the selected scenario's turns before the editor builds its draft from them. A turn the live update
 * shortened (`truncatedExpectation`) is loaded whole by id first, because the editor re-registers every turn
 * and would otherwise save the shortened completion text or tool-call arguments.
 */
export default function LlmConversationForm({
  connectionParams,
  initialScenarioName,
}: LlmConversationFormProps) {
  // Read once at mount: the parent remounts via `key` when the selection changes.
  const [listedTurns] = useState<JsonListItem[] | null>(() => {
    if (!initialScenarioName) return null;
    const scenario = listConversationScenarios(useDashboardStore.getState().activeExpectations)
      .find((s) => s.scenarioName === initialScenarioName);
    return scenario ? (scenario.expectations as JsonListItem[]) : null;
  });
  const anyShortened = !!listedTurns && listedTurns.some((turn) => !!turn.truncatedExpectation);
  const [wholeTurns, setWholeTurns] = useState<JsonListItem[] | null>(anyShortened ? null : listedTurns);
  const [loadError, setLoadError] = useState<string | null>(null);

  useEffect(() => {
    if (!anyShortened || !listedTurns) return;
    let current = true;
    Promise.all(listedTurns.map((turn) => loadWholeExpectation(connectionParams, turn))).then(
      (turns) => { if (current) setWholeTurns(turns); },
      (e: unknown) => { if (current) setLoadError(errorMessage(e)); },
    );
    return () => { current = false; };
  }, [anyShortened, listedTurns, connectionParams]);

  if (loadError) {
    return (
      <Alert severity="error" variant="outlined" data-testid="llm-conversation-load-error">
        Could not load the whole conversation, so it cannot be edited: {loadError}
      </Alert>
    );
  }
  if (anyShortened && !wholeTurns) {
    return (
      <Typography variant="body2" color="text.secondary" data-testid="llm-conversation-loading">
        Loading the whole conversation…
      </Typography>
    );
  }
  return (
    <LlmConversationEditor
      connectionParams={connectionParams}
      initialScenarioName={initialScenarioName}
      scenarioTurns={wholeTurns}
    />
  );
}

function LlmConversationEditor({
  connectionParams,
  initialScenarioName,
  scenarioTurns,
}: LlmConversationFormProps & { scenarioTurns: JsonListItem[] | null }) {
  // Built once: the parent remounts via `key` when the selection changes.
  const [initial] = useState(() =>
    scenarioTurns && scenarioTurns.length > 0
      ? draftFromScenarioExpectations(scenarioTurns)
      : { draft: emptyDraft(), ids: [] as string[] },
  );

  const [draft, setDraft] = useState<ConversationDraft>(initial.draft);
  const [existingIds] = useState<string[]>(initial.ids);
  const editingScenario = initialScenarioName ?? '';
  const [registering, setRegistering] = useState(false);
  const [error, setError] = useState<{ title?: string; error: unknown } | null>(null);
  const [snackOpen, setSnackOpen] = useState(false);
  const [registrationResult, setRegistrationResult] = useState<Record<string, unknown> | null>(null);

  const handleRegister = useCallback(async () => {
    setRegistering(true);
    setError(null);
    try {
      const baseUrl = buildBaseUrl(connectionParams);

      // The ids to clear MUST come from the server, not from the dashboard's
      // `activeExpectations`. That array is a capped page (100), so for a server
      // holding more expectations than that, a scenario's turns can be partly
      // outside it. Clearing only the visible ids and then registering the new
      // turns would leave the invisible ones behind — the duplicate-scenario bug
      // the clear below exists to prevent, reintroduced silently and only on
      // busy servers.
      let authoritativeIds = existingIds;
      if (editingScenario) {
        try {
          const res = await fetch(`${baseUrl}/mockserver/retrieve?type=active_expectations&format=json`, {
            method: 'PUT',
            headers: { 'Content-Type': 'application/json' },
            body: '{}',
          });
          if (res.ok) {
            const all = (await res.json()) as unknown;
            if (Array.isArray(all)) {
              const ids = idsForScenario(all, editingScenario);
              // Only trust a non-empty answer: an empty list here more likely
              // means the shape was not what we expected than that the scenario
              // has no turns, and clearing nothing is safer than clearing wrongly.
              if (ids.length > 0) authoritativeIds = ids;
            }
          }
        } catch {
          // Fall back to the ids we can see. Registering with a partial clear is
          // still better than refusing to save the user's edit.
        }
      }

      const idsToReuse =
        editingScenario && authoritativeIds.length === draft.turns.length
          ? authoritativeIds
          : undefined;

      // When editing an existing conversation and the turn count has changed,
      // the old expectations can't be reused 1:1. Clear them first so we don't
      // orphan a duplicate scenario with stale expectations.
      if (editingScenario && authoritativeIds.length > 0 && !idsToReuse) {
        for (const oldId of authoritativeIds) {
          const clearRes = await fetch(`${baseUrl}/mockserver/clear?type=expectations`, {
            method: 'PUT',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ id: oldId }),
          });
          // Abort if a clear fails (e.g. auth-enforced 403) — otherwise we'd
          // register the new turns on top of the un-cleared old ones, recreating
          // the duplicate-scenario bug this is meant to prevent.
          if (!clearRes.ok) {
            setError({ title: `Could Not Clear Turn ${oldId}, So Nothing Was Registered`, error: await serverError(clearRes) });
            setRegistering(false);
            return;
          }
        }
      }

      const args = conversationToMcpArgs(draft, idsToReuse);
      const result = await callMcpTool(baseUrl, 'create_llm_conversation', args);
      if (result.ok) {
        setSnackOpen(true);
        setRegistrationResult(result.result ?? null);
      } else {
        setError({ error: typeof result.error === 'string' ? result.error : JSON.stringify(result.error, null, 2) });
      }
    } catch (err) {
      setError({ error: err });
    } finally {
      setRegistering(false);
    }
  }, [connectionParams, draft, editingScenario, existingIds]);

  const canRegister = draft.path.trim().length > 0 && draft.turns.length > 0 && !hasRangeErrors(draft.turns);

  return (
    <>
      {/* Conversation basics */}
      <Paper variant="outlined" sx={{ p: 2 }}>
        <Typography variant="subtitle2" sx={{ fontSize: '0.78rem', fontWeight: 600, mb: 1, textTransform: 'uppercase', letterSpacing: 0.5, color: 'text.secondary' }}>
          1 · Conversation basics
        </Typography>
        <ConversationWizardStep1
          provider={draft.provider}
          path={draft.path}
          model={draft.model}
          isolateBy={draft.isolateBy}
          onProviderChange={(provider: ProviderName) => setDraft((d) => ({ ...d, provider }))}
          onPathChange={(path: string) => setDraft((d) => ({ ...d, path }))}
          onModelChange={(model: string) => setDraft((d) => ({ ...d, model }))}
          onIsolateByChange={(isolateBy?: IsolationConfig) =>
            setDraft((d) => ({ ...d, isolateBy }))
          }
        />
      </Paper>

      {/* Turns */}
      <Paper variant="outlined" sx={{ p: 2 }}>
        <Typography variant="subtitle2" sx={{ fontSize: '0.78rem', fontWeight: 600, mb: 1, textTransform: 'uppercase', letterSpacing: 0.5, color: 'text.secondary' }}>
          2 · Turns
        </Typography>
        <ConversationWizardStep2
          turns={draft.turns}
          onTurnsChange={(turns: TurnDraft[]) => setDraft((d) => ({ ...d, turns }))}
        />
      </Paper>

      {/* Review + Register */}
      <Paper variant="outlined" sx={{ p: 2 }}>
        <Typography variant="subtitle2" sx={{ fontSize: '0.78rem', fontWeight: 600, mb: 1, textTransform: 'uppercase', letterSpacing: 0.5, color: 'text.secondary' }}>
          3 · Review &amp; register
        </Typography>
        <Divider sx={{ mb: 1 }} />
        <ConversationWizardStep3 draft={draft} />
        <Box sx={{ mt: 2, display: 'flex', gap: 1, alignItems: 'center' }}>
          <Button
            variant="contained"
            size="small"
            onClick={() => void handleRegister()}
            disabled={registering || !canRegister}
          >
            {registering
              ? 'Registering…'
              : editingScenario
                ? existingIds.length === draft.turns.length
                  // Count the TURNS being written, not `existingIds.length`. The
                  // latter is the dashboard's capped page of visible ids (≤100),
                  // which under-counts a scenario on a busy server; the update
                  // writes one expectation per draft turn, so that is the real
                  // count. In this branch the two are equal by the guard above,
                  // so this is the same number sourced correctly rather than from
                  // the window.
                  ? `Update ${draft.turns.length} expectation${draft.turns.length === 1 ? '' : 's'}`
                  : `Replace conversation (${draft.turns.length} turns)`
                : 'Register on server'}
          </Button>
          {editingScenario ? (
            existingIds.length === draft.turns.length ? (
              <Typography variant="caption" color="success.main" sx={{ fontSize: '0.7rem' }}>
                Editing — the existing expectation IDs will be reused so this updates in place.
              </Typography>
            ) : (
              <Typography variant="caption" color="warning.main" sx={{ fontSize: '0.7rem' }}>
                Turn count changed — the old expectations will be removed and replaced.
              </Typography>
            )
          ) : (
            <Typography variant="caption" color="text.secondary" sx={{ fontSize: '0.7rem' }}>
              Pick an existing conversation above to update it in place, or leave blank to create a new one.
            </Typography>
          )}
        </Box>
        {error && <ErrorAlert error={error.error} title={error.title} sx={{ mt: 2 }} />}
        {registrationResult && (
          <Alert severity="success" sx={{ mt: 2 }}>
            <Typography variant="body2">
              Conversation registered.
              {Boolean(registrationResult['scenarioName']) && (
                <> Scenario: <code>{String(registrationResult['scenarioName'])}</code></>
              )}
            </Typography>
            {Array.isArray(registrationResult['states']) && (
              <Box component="pre" sx={{ fontFamily: monospaceFontFamily, fontSize: '0.7rem', whiteSpace: 'pre-wrap', m: 0, mt: 0.5 }}>
                {JSON.stringify(registrationResult['states'], null, 2)}
              </Box>
            )}
          </Alert>
        )}
      </Paper>

      <Snackbar
        open={snackOpen}
        autoHideDuration={4000}
        onClose={() => setSnackOpen(false)}
        message="Conversation registered"
      />
    </>
  );
}
