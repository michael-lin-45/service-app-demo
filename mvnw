#!/bin/sh
# Root compatibility entry for the Spring bank.
cd "$(dirname "$0")/demo/mobile-bank-spring-ai" || exit 1
exec sh ./mvnw "$@"
