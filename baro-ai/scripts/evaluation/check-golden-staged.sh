#!/bin/sh
# Git supplies an index relative to the repository root in some environments.
set -eu
case "${GIT_INDEX_FILE:-}" in
    ''|/*) ;;
    *) export GIT_INDEX_FILE="$PWD/$GIT_INDEX_FILE" ;;
esac

check_changed() {
    module=$1
    shift
    if git diff --cached --quiet --no-renames -- "$@"; then
        return 0
    else
        status=$?
        [ "$status" -eq 1 ] || exit "$status"
    fi
    (cd baro-ai/scripts/evaluation && python3 -m "$module" --staged)
}

check_changed cart_recipe.integrity \
    'baro-ai/data/cart-recipe/golden/v3/*.json' \
    'baro-ai/data/cart-recipe/golden/phase6/result.json' \
    'baro-ai/data/cart-recipe/golden/integrated-live/result.json'
check_changed cart_recipe.metrics 'baro-ai/docs/reports/cart-recipe-metrics.md' 'baro-ai/data/cart-recipe/results/http-metrics.json'
