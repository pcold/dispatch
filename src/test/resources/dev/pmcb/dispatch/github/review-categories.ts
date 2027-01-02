// The categories of the shared review, for CategorySpec. Take each list unchanged from pcold/actions:
// DEFECT_CATEGORIES from claude-review/src/defectCategories.ts, NIT_CATEGORIES from claude-review/src/review.ts.
// Last taken from commit b257065d3901693114dedefb4dae4abd3a0da1c2.
export const DEFECT_CATEGORIES = [
  'logic-error',
  'parsing-edge-case',
  'config-default',
  'missing-test',
  'concurrency',
  'error-handling',
  'security',
  'compatibility',
  'docs-mismatch',
  'rule-violation',
] as const;
export const NIT_CATEGORIES = ['naming', 'style', 'docs', 'tests', 'clarity', 'other'] as const;
