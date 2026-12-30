/**
 * One reason a value failed a JSON or XML schema check, as the server's explain, explainUnmatched and debugMismatch
 * responses give it in `schemaProblems` (keyed by field name, like `differences`). The server has already redacted
 * and bounded every value; the dashboard only lays it out.
 */
export interface SchemaProblem {
  kind: string;
  schemaType?: 'JSON_SCHEMA' | 'XML_SCHEMA';
  keyword?: string;
  location?: string;
  pointer?: string;
  expected?: string;
  found?: string;
  branch?: string;
  message: string;
  hint?: string;
}

export type SchemaProblemsByField = Record<string, SchemaProblem[]>;
