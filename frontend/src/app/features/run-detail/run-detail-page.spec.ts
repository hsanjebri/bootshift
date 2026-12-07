import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { ComponentFixture, TestBed } from '@angular/core/testing';
import { signal } from '@angular/core';
import { provideRouter } from '@angular/router';

import { RunReport } from '../../core/report.model';
import { RunEvents } from '../../core/run-events';
import { Run } from '../../core/run.model';
import { aRun } from '../../testing/fixtures';
import { RunDetailPage, describeReportEvent } from './run-detail-page';

const RUN = '/api/v1/runs/r1';

const REPORT: RunReport = {
  scan: {
    eligible: true, reason: null, experimental: false, bootVersion: '3.5.16', javaVersion: 17, modules: ['.'],
    starters: ['spring-boot-starter-web'], dockerTests: false, difficulty: 'EASY',
    reviewByHand: [{ id: 'jackson3-null-for-primitives', title: 'Jackson 3 rejects null for primitives', detail: 'Check request bodies.',
      evidence: ['src/main/java/A.java'] }],
    notVerified: [],
  },
  recipeSteps: [{
    id: 's1', step: 'BOOT_4_0', recipe: 'org.openrewrite.java.spring.boot4.UpgradeSpringBoot_4_0', outcome: 'EXITED', exitCode: 0,
    durationMs: 60000, commitSha: 'abc1234def', insertions: 3, deletions: 2, createdAt: '2026-12-07T10:00:00Z',
    files: [{ path: 'pom.xml', oldPath: 'pom.xml', changeType: 'MODIFY', insertions: 3, deletions: 2 }],
  }],
  comparison: {
    verdict: 'NEW_FAILURES', baseline: { testsRun: 5, testsFailed: 0, testsSkipped: 0 },
    after: { testsRun: 5, testsFailed: 1, testsSkipped: 0 },
    newFailures: [{ fingerprint: 'f', type: 'TEST', module: '.', file: 'a.GreetingTest', line: null, symbol: 'posts', message: 'expected 200',
      isNew: true }],
    fixed: [], stillFailing: [],
  },
  guardFindings: [
    { rule: 'test-disabled', severity: 'DRAFT', path: 'src/test/java/a/GreetingTest.java', detail: 'Adds @Disabled or @Ignore' },
    { rule: 'dependency-added', severity: 'INFO', path: 'pom.xml', detail: 'Adds a:b' },
  ],
  diffAvailable: true,
};

describe('RunDetailPage (report)', () => {
  let http: HttpTestingController;
  let fixture: ComponentFixture<RunDetailPage>;

  beforeEach(() => {
    TestBed.configureTestingModule({
      imports: [RunDetailPage],
      providers: [
        provideRouter([]),
        provideHttpClient(),
        provideHttpClientTesting(),
        {
          provide: RunEvents,
          useValue: { connect: () => ({ events: signal([]), connection: signal('live'), finished: signal(false), close: () => {} }) },
        },
      ],
    });
    http = TestBed.inject(HttpTestingController);
  });

  async function render(report: RunReport, run: Partial<Run> = {}) {
    fixture = TestBed.createComponent(RunDetailPage);
    fixture.componentRef.setInput('id', 'r1');
    fixture.autoDetectChanges();
    TestBed.tick();
    http.expectOne(RUN).flush(aRun({ id: 'r1', status: 'DRAFT', ...run }));
    http.expectOne(`${RUN}/builds`).flush([]);
    http.expectOne(`${RUN}/report`).flush(report);
    await fixture.whenStable();
    return fixture.nativeElement as HTMLElement;
  }

  it('shows the scan, recipe commits, comparison and review-by-hand items', async () => {
    const el = await render(REPORT);

    expect(el.querySelector('[aria-labelledby="scan-title"]')?.textContent).toContain('3.5.16');
    const recipes = el.querySelector('[aria-labelledby="recipes-title"]')?.textContent;
    expect(recipes).toContain('UpgradeSpringBoot_4_0');
    expect(recipes).toContain('abc1234');
    expect(recipes).toContain('pom.xml');
    const comparison = el.querySelector('[aria-labelledby="comparison-title"]')?.textContent;
    expect(comparison).toContain('New failures');
    expect(comparison).toContain('GreetingTest › posts');
    expect(el.querySelector('[aria-labelledby="review-title"]')?.textContent).toContain('Jackson 3 rejects null for primitives');
    const guards = el.querySelector('[aria-labelledby="guards-title"]');
    expect(guards?.querySelectorAll('li')).toHaveLength(2);
    expect(guards?.querySelector('[data-severity="DRAFT"]')?.textContent).toContain('Draft only');
    expect(guards?.textContent).toContain('Adds @Disabled or @Ignore');
  });

  it('links to the pull request the run opened', async () => {
    const url = 'https://github.com/o/r/pull/12';
    const el = await render(REPORT, { prUrl: url, draft: true });

    const link = el.querySelector<HTMLAnchorElement>(`a[href="${url}"]`);
    expect(link?.textContent).toContain('Open draft pull request');
    expect(link?.rel).toContain('noopener');
  });

  it('shows no pull request link before one is opened', async () => {
    const el = await render(REPORT);

    expect(el.querySelector('a[href^="https://github.com"]')).toBeNull();
  });

  it('says when the guards found nothing', async () => {
    const el = await render({ ...REPORT, guardFindings: [] });

    expect(el.querySelector('[aria-labelledby="guards-title"]')?.textContent).toContain('Nothing to report');
  });

  it('loads the diff only when asked', async () => {
    const el = await render(REPORT);
    http.expectNone(`${RUN}/diff`);

    (Array.from(el.querySelectorAll('button')).find((b) => b.textContent?.includes('View diff')) as HTMLButtonElement).click();
    TestBed.tick();
    http.expectOne(`${RUN}/diff`).flush('diff --git a/pom.xml b/pom.xml\n-  <version>3.5.16</version>\n+  <version>4.1.2</version>\n');
    await fixture.whenStable();

    expect(el.querySelector('.diff [data-kind="add"]')?.textContent).toContain('4.1.2');
    expect(el.querySelector('.diff [data-kind="del"]')?.textContent).toContain('3.5.16');
  });

  it('shows why a project is not eligible', async () => {
    const el = await render({ ...REPORT, scan: { ...REPORT.scan!, eligible: false, reason: 'Gradle builds are not supported' },
      recipeSteps: [], comparison: null, guardFindings: [], diffAvailable: false });

    expect(el.querySelector('[role="alert"]')?.textContent).toContain('Gradle builds are not supported');
    expect(el.querySelector('[aria-labelledby="recipes-title"]')).toBeNull();
  });

  it('describes report events for the activity log', () => {
    expect(describeReportEvent('RECIPE_STEP_FINISHED', {
      recipe: 'dev.bootshift.UpgradeSpringBoot_4_1', outcome: 'EXITED', exitCode: 0, commitSha: 'a', files: 2, insertions: 4, deletions: 1,
    })).toBe('UpgradeSpringBoot_4_1: 2 file(s) changed (+4 -1)');
    expect(describeReportEvent('COMPARISON_FINISHED', { verdict: 'PASSES', newFailures: 0, fixed: 1, stillFailing: 0 }))
      .toBe('Compared with the baseline: No new failures (0 new, 1 fixed, 0 still failing)');
    expect(describeReportEvent('GUARDS_FINISHED', { block: 0, draft: 1, review: 0, info: 2 }))
      .toBe('Guards: 0 refused, 1 draft only, 0 to review, 2 listed');
    expect(describeReportEvent('GUARDS_FINISHED', { block: 0, draft: 0, review: 0, info: 0 })).toBe('Guards: nothing to report');
    expect(describeReportEvent('PULL_REQUEST_OPENED', { number: 12, draft: true, updated: false })).toBe('Opened draft pull request #12');
    expect(describeReportEvent('PULL_REQUEST_OPENED', { number: 9, draft: false, updated: true })).toBe('Updated pull request #9');
    expect(describeReportEvent('LOG', {})).toBeNull();
  });
});
