import Box from '@mui/material/Box';
import Chip from '@mui/material/Chip';
import Typography from '@mui/material/Typography';
import type { SchemaProblem } from '../lib/schemaProblems';
import { monospaceFontFamily } from '../theme';

/** The schema problems behind one field's difference: where, what failed, and the server's hint. */
export default function SchemaProblemList({ field, problems }: { field: string; problems?: SchemaProblem[] }) {
  if (!problems || problems.length === 0) return null;
  return (
    <Box component="ul" aria-label={`${field} schema problems`} sx={{ listStyle: 'none', m: 0, pl: 2, py: 0.25 }}>
      {problems.map((problem, i) => (
        <Typography
          key={i}
          component="li"
          variant="caption"
          color="text.secondary"
          sx={{ display: 'flex', alignItems: 'baseline', gap: 0.75, flexWrap: 'wrap', fontSize: '0.7rem', wordBreak: 'break-word' }}
        >
          <Chip
            size="small"
            variant="outlined"
            label={problem.keyword ?? problem.kind.toLowerCase()}
            sx={{ height: 16, fontSize: '0.65rem', fontFamily: monospaceFontFamily }}
          />
          {problem.location && (
            <Box component="code" sx={{ fontFamily: monospaceFontFamily, fontWeight: 600 }}>{problem.location}</Box>
          )}
          <span>
            {problem.message}
            {problem.branch && ` (${problem.branch})`}
          </span>
          {problem.hint && <em>{problem.hint}</em>}
        </Typography>
      ))}
    </Box>
  );
}
