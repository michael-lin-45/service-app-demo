"""Resolve actual SKILL python references; validate repository and optional sandbox bytes."""
import argparse
import hashlib
import json
import re
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]

def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--sandbox', type=Path)
    args = parser.parse_args()
    rows, failures = [], []
    documents = (list((ROOT / 'demo/mobile-bank-spring-ai/skills').rglob('SKILL.md'))
                 + list((ROOT / 'demo/mobile-bank-spring-ai/src/main/java/com/mobileagent/app/tools').glob('*.java'))
                 + list((ROOT / 'demo/mobile-bank-spring-ai/src/main/resources/prompts').glob('*.md')))
    for skill in sorted(documents):
        text = skill.read_text(encoding='utf-8')
        for reference in sorted(set(re.findall(r'python(?:3)?\s+(scripts/[^\s"\']+?\.py)', text))):
            path = (ROOT / reference).resolve()
            row = {'skill': str(skill.relative_to(ROOT)), 'reference': reference, 'repository_exists': path.is_file()}
            if not path.is_relative_to(ROOT) or not path.is_file():
                failures.append({'skill': row['skill'], 'reference': reference, 'reason': 'missing repository asset'})
            else:
                row['sha256'] = hashlib.sha256(path.read_bytes()).hexdigest()
                if args.sandbox:
                    other = args.sandbox.resolve() / reference
                    row['sandbox_matches'] = other.is_file() and hashlib.sha256(other.read_bytes()).hexdigest() == row['sha256']
                    if not row['sandbox_matches']: failures.append({'reference': reference, 'reason': 'missing or changed sandbox asset'})
            rows.append(row)
    assert rows, 'No declared python assets found'
    result = {'status': 'FAIL' if failures else 'PASS', 'references': rows, 'failures': failures}
    print(json.dumps(result, ensure_ascii=False, indent=2))
    return 1 if failures else 0

if __name__ == '__main__':
    raise SystemExit(main())
