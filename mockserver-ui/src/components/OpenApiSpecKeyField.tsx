import TextField from '@mui/material/TextField';
import type { SxProps, Theme } from '@mui/material/styles';
import { specKeyError } from '../lib/openapiImport';

interface OpenApiSpecKeyFieldProps {
  value: string;
  onChange: (value: string) => void;
  sx?: SxProps<Theme>;
}

/**
 * The optional spec key input of an OpenAPI import form. Shows the problem in
 * place of the helper text when the key breaks the server's rule; the form
 * should also disable its Import button then (see {@link specKeyError}).
 */
export default function OpenApiSpecKeyField({ value, onChange, sx }: OpenApiSpecKeyFieldProps) {
  const problem = specKeyError(value);
  return (
    <TextField
      value={value}
      onChange={(e) => onChange(e.target.value)}
      label="Spec key (optional)"
      placeholder="petstore"
      fullWidth
      size="small"
      spellCheck={false}
      sx={sx}
      error={problem !== null}
      helperText={problem ?? "Name this import. Re-importing under the same key replaces the previous version's expectations."}
    />
  );
}
