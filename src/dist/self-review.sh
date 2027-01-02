#!/bin/sh
# self-review.sh [interrogate]: starts the self-review of the Kotlin version. Sessions run it as $DISPATCH_ENGINE/self-review.sh.
exec "$(dirname "$0")/bin/dispatch" --self-review "$@"
