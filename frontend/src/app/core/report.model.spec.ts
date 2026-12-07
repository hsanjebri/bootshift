import { parseDiff, recipeName } from './report.model';

describe('report model', () => {
  it('names recipes by their last segment', () => {
    expect(recipeName('org.openrewrite.java.spring.boot4.UpgradeSpringBoot_4_0')).toBe('UpgradeSpringBoot_4_0');
  });

  it('types the lines of a unified diff', () => {
    const { lines, cut } = parseDiff(
      ['diff --git a/pom.xml b/pom.xml', 'index 1..2 100644', '--- a/pom.xml', '+++ b/pom.xml', '@@ -1,3 +1,3 @@', ' <project>',
        '-  <version>3.5.16</version>', '+  <version>4.1.2</version>', ''].join('\n'),
    );

    expect(cut).toBe(false);
    expect(lines.map((l) => l.kind)).toEqual(['file', 'meta', 'meta', 'meta', 'hunk', 'context', 'del', 'add']);
  });

  it('cuts long diffs', () => {
    const { lines, cut } = parseDiff('+a\n+b\n+c\n', 2);

    expect(lines).toHaveLength(2);
    expect(cut).toBe(true);
  });
});
