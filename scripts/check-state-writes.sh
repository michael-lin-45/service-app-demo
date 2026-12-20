#!/bin/bash
# P8 Phase 3: State write audit check
# Flags direct put(OrchestrationStateKeys.*) calls outside OrchestrationStateWriter.java
# Run manually or in CI: bash scripts/check-state-writes.sh
# Exit 0 = clean, Exit 1 = violations found

VIOLATIONS=$(grep -rn '\.put(OrchestrationStateKeys\.' "$(dirname "$0")/../demo/mobile-bank-spring-ai/src/main/java/" --include="*.java" \
  | grep -v 'OrchestrationStateWriter.java' \
  | grep -v 'OrchestrationGraphConfig.java.*strategies\.put')

if [ -z "$VIOLATIONS" ]; then
  echo "✓ No direct state key writes outside OrchestrationStateWriter"
  exit 0
else
  echo "✗ Direct state key writes found (should use OrchestrationStateWriter):"
  echo "$VIOLATIONS"
  exit 1
fi
