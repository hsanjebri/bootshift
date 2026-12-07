import { BuildFailure } from './build.model';

/** Mirrors dev.bootshift.web.RunReport, from GET /api/v1/runs/{id}/report. */
export interface RunReport {
  scan: Scan | null;
  recipeSteps: RecipeStep[];
  comparison: Comparison | null;
  guardFindings: GuardFinding[];
  diffAvailable: boolean;
}

export type GuardSeverity = 'BLOCK' | 'DRAFT' | 'REVIEW' | 'INFO';

/** Mirrors dev.bootshift.guard.GuardFinding. */
export interface GuardFinding {
  rule: string;
  severity: GuardSeverity;
  path: string;
  detail: string;
}

export const SEVERITY_LABELS: Record<GuardSeverity, string> = {
  BLOCK: 'Refused',
  DRAFT: 'Draft only',
  REVIEW: 'Review',
  INFO: 'Listed',
};

export interface Scan {
  eligible: boolean;
  reason: string | null;
  experimental: boolean;
  bootVersion: string | null;
  javaVersion: number | null;
  modules: string[];
  starters: string[];
  dockerTests: boolean;
  difficulty: 'EASY' | 'MEDIUM' | 'HARD';
  reviewByHand: Risk[];
  notVerified: string[];
}

export interface Risk {
  id: string;
  title: string;
  detail: string;
  evidence: string[];
}

export interface RecipeStep {
  id: string;
  step: string;
  recipe: string;
  outcome: 'EXITED' | 'TIMED_OUT' | 'CANCELLED';
  exitCode: number | null;
  durationMs: number;
  commitSha: string | null;
  insertions: number;
  deletions: number;
  files: ChangedFile[];
  createdAt: string;
}

export interface ChangedFile {
  path: string;
  oldPath: string;
  changeType: 'ADD' | 'MODIFY' | 'DELETE' | 'RENAME' | 'COPY';
  insertions: number;
  deletions: number;
}

export type Verdict = 'PASSES' | 'NEW_FAILURES' | 'DOES_NOT_COMPILE' | 'DID_NOT_FINISH';

export interface Comparison {
  verdict: Verdict;
  baseline: Counts;
  after: Counts;
  newFailures: BuildFailure[];
  fixed: BuildFailure[];
  stillFailing: BuildFailure[];
}

export interface Counts {
  testsRun: number;
  testsFailed: number;
  testsSkipped: number;
}

export const VERDICT_LABELS: Record<Verdict, string> = {
  PASSES: 'No new failures',
  NEW_FAILURES: 'New failures',
  DOES_NOT_COMPILE: 'Does not compile',
  DID_NOT_FINISH: 'Did not finish',
};

/** The short recipe name, e.g. UpgradeSpringBoot_4_0. */
export function recipeName(recipe: string): string {
  return recipe.slice(recipe.lastIndexOf('.') + 1);
}

export type DiffLineKind = 'file' | 'hunk' | 'add' | 'del' | 'meta' | 'context';

export interface DiffLine {
  kind: DiffLineKind;
  text: string;
}

/** Splits a unified diff into typed lines for display. Long diffs are cut at {@code max} lines. */
export function parseDiff(diff: string, max = 4000): { lines: DiffLine[]; cut: boolean } {
  const all = diff.split('\n');
  if (all.at(-1) === '') all.pop();
  const lines = all.slice(0, max).map((text): DiffLine => ({ kind: kindOf(text), text }));
  return { lines, cut: all.length > max };
}

function kindOf(text: string): DiffLineKind {
  if (text.startsWith('diff --git')) return 'file';
  if (text.startsWith('@@')) return 'hunk';
  if (text.startsWith('+++') || text.startsWith('---') || text.startsWith('index ') || text.startsWith('[bootshift]')) {
    return 'meta';
  }
  if (text.startsWith('new file') || text.startsWith('deleted file') || text.startsWith('rename ') || text.startsWith('similarity')) {
    return 'meta';
  }
  if (text.startsWith('+')) return 'add';
  if (text.startsWith('-')) return 'del';
  return 'context';
}
