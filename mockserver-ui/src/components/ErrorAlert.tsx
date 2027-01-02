import { useId, useState } from 'react';
import Alert, { type AlertProps } from '@mui/material/Alert';
import AlertTitle from '@mui/material/AlertTitle';
import Box from '@mui/material/Box';
import Button from '@mui/material/Button';
import Collapse from '@mui/material/Collapse';
import Link from '@mui/material/Link';
import type { SxProps, Theme } from '@mui/material/styles';
import {
  describeError,
  isFeatureUnavailable,
  MAX_DETAILS_LENGTH,
  MAX_MESSAGE_LENGTH,
  shorten,
  visibleText,
  type DisplayError,
} from '../lib/serverError';
import { monospaceFontFamily } from '../theme';

interface ErrorAlertProps {
  /** What failed: any caught value, a {@link DisplayError}, or a message. */
  error?: unknown;
  /** A message of the dashboard's own, used when `error` is not given. */
  message?: string;
  /** Fuller text shown under Details, used with `message`. */
  details?: string;
  /** A Title Case heading, such as "Could Not Save". */
  title?: string;
  /**
   * Shown instead, as information, when the server does not offer the feature (see {@link isFeatureUnavailable}).
   * `message` is used only when the server gave no reason of its own.
   */
  unavailable?: { title: string; message: string };
  severity?: AlertProps['severity'];
  variant?: AlertProps['variant'];
  onClose?: AlertProps['onClose'];
  /** Buttons shown beside the alert, such as a retry. */
  action?: AlertProps['action'];
  sx?: SxProps<Theme>;
  'data-testid'?: string;
}

/** Most problems listed before the rest are counted. */
const MAX_PROBLEMS_SHOWN = 25;

const clipped = { overflowWrap: 'anywhere', whiteSpace: 'pre-wrap' } as const;

/** Only the project's own errors page is linked; any other URL stays in the text under Details. */
const DOCS_ORIGIN = 'https://www.mock-server.com';

function docsLink(url: string | undefined): string | undefined {
  if (!url) return undefined;
  try {
    return new URL(url).origin === DOCS_ORIGIN ? url : undefined;
  } catch {
    return undefined;
  }
}

/** Cut first, then escape, so a cut never splits an escape. */
function bounded(text: string, max: number = MAX_MESSAGE_LENGTH): string {
  return visibleText(shorten(text, max));
}

/**
 * The one way the dashboard shows an error: the server's message as it sent it, its hint or fix, the problems it
 * listed, and the whole text it sent under Details. The alert is announced when it appears, but takes no focus.
 */
export default function ErrorAlert({
  error,
  message,
  details,
  title,
  unavailable,
  severity = 'error',
  variant,
  onClose,
  action,
  sx,
  'data-testid': dataTestId,
}: ErrorAlertProps) {
  const [detailsOpen, setDetailsOpen] = useState(false);
  const detailsId = useId();

  const described: DisplayError =
    error !== undefined && error !== null
      ? describeError(error)
      : { message: message ?? '', details };
  const notOffered = !!unavailable && error !== undefined && error !== null && isFeatureUnavailable(error);
  // a server without error kinds answers an unknown endpoint with an empty 404, which says nothing to show
  const shown: DisplayError =
    notOffered && !described.kind ? { ...described, message: unavailable.message, details: described.details ?? described.message } : described;
  const shownTitle = notOffered ? unavailable.title : title;
  const shownSeverity = notOffered ? 'info' : severity;
  const allProblems = shown.problems ?? [];
  const problems = allProblems.slice(0, MAX_PROBLEMS_SHOWN);
  const notShown = (shown.problemsNotShown ?? 0) + (allProblems.length - problems.length);
  const shortMessage = bounded(shown.message);
  const messageCut = shown.message.length > MAX_MESSAGE_LENGTH;
  const shownDetails =
    shown.details && shown.details.trim() !== shown.message.trim()
      ? bounded(shown.details, MAX_DETAILS_LENGTH)
      : messageCut
        ? bounded(shown.message, MAX_DETAILS_LENGTH)
        : undefined;
  const label = [shown.status !== undefined ? `HTTP ${shown.status}` : undefined, shown.kind].filter(Boolean).join(' · ');
  const docs = docsLink(shown.docs);

  return (
    <Alert
      severity={shownSeverity}
      variant={variant}
      onClose={onClose}
      action={action}
      sx={[{ '& .MuiAlert-message': { minWidth: 0, flex: 1 } }, ...(Array.isArray(sx) ? sx : sx ? [sx] : [])]}
      data-testid={dataTestId}
    >
      {shownTitle && <AlertTitle>{shownTitle}</AlertTitle>}
      <Box
        data-testid="error-alert-message"
        role="region"
        aria-label="Error message"
        tabIndex={0}
        sx={{ ...clipped, maxHeight: '8em', overflowY: 'auto' }}
      >
        {shortMessage}
      </Box>
      {shown.hint && <Box sx={{ ...clipped, mt: 0.5 }}>Hint: {bounded(shown.hint)}</Box>}
      {problems.length > 0 && (
        <Box
          component="ul"
          aria-label="Problems"
          tabIndex={0}
          sx={{ m: 0, mt: 0.5, pl: 2.5, maxHeight: '16em', overflowY: 'auto', fontFamily: monospaceFontFamily, fontSize: '0.8rem' }}
        >
          {problems.map((problem, i) => (
            <Box component="li" key={i} sx={clipped}>
              {bounded(problem.headline)}
              {problem.hint && (
                <Box component="span" sx={{ display: 'block', fontFamily: 'inherit' }}>
                  Hint: {bounded(problem.hint)}
                </Box>
              )}
            </Box>
          ))}
          {notShown > 0 && <Box component="li">and {notShown} more not shown</Box>}
        </Box>
      )}
      {shown.excerpt && (
        // not wrapped, so the caret line stays under the position it marks
        <Box
          component="pre"
          tabIndex={0}
          aria-label="Excerpt"
          sx={{ m: 0, mt: 0.5, p: 1, fontFamily: monospaceFontFamily, fontSize: '0.8rem', whiteSpace: 'pre', overflowX: 'auto', bgcolor: 'action.hover', borderRadius: 1 }}
        >
          {bounded(shown.excerpt, MAX_DETAILS_LENGTH)}
        </Box>
      )}
      {shown.fix && <Box sx={{ ...clipped, mt: 0.5 }}>Fix: {bounded(shown.fix)}</Box>}
      {(label || docs || shownDetails) && (
        <Box sx={{ mt: 0.5, display: 'flex', flexWrap: 'wrap', alignItems: 'center', columnGap: 1.5, rowGap: 0.25 }}>
          {label && (
            <Box component="span" sx={{ fontFamily: monospaceFontFamily, fontSize: '0.72rem', opacity: 0.85 }}>
              {label}
            </Box>
          )}
          {docs && (
            <Link href={docs} target="_blank" rel="noopener noreferrer" variant="caption" sx={{ color: 'inherit' }}>
              About This Error
            </Link>
          )}
          {shownDetails && (
            <Button
              size="small"
              color="inherit"
              aria-expanded={detailsOpen}
              aria-controls={detailsOpen ? detailsId : undefined}
              onClick={() => setDetailsOpen((open) => !open)}
              sx={{ p: 0, minWidth: 0, textTransform: 'none', fontSize: '0.75rem', textDecoration: 'underline' }}
            >
              {detailsOpen ? 'Hide Details' : 'Details'}
            </Button>
          )}
        </Box>
      )}
      {shownDetails && (
        <Collapse in={detailsOpen} unmountOnExit>
          <Box
            id={detailsId}
            component="pre"
            tabIndex={0}
            aria-label="Error details"
            sx={{
              mt: 0.5,
              mb: 0,
              p: 1,
              fontFamily: monospaceFontFamily,
              fontSize: '0.72rem',
              ...clipped,
              bgcolor: 'action.hover',
              borderRadius: 1,
              maxHeight: 240,
              overflow: 'auto',
            }}
          >
            {shownDetails}
          </Box>
        </Collapse>
      )}
    </Alert>
  );
}
