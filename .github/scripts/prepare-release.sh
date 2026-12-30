#!/usr/bin/env bash
# Resolve the checked-out source once, then publish the authoritative Android metadata.
set -euo pipefail

source_sha=$(git rev-parse HEAD)
git merge-base --is-ancestor "$source_sha" refs/remotes/origin/main || {
    echo '::error::The selected source must be in origin/main history.'
    exit 1
}

config=buildSrc/src/main/kotlin/Helpers.kt
version=$(sed -n 's/^ *versionName = "\([0-9.]*\)"$/\1/p' "$config" | sort -u)
version_code=$(sed -n 's/^ *versionCode = \([0-9]*\)$/\1/p' "$config" | sort -u)
[[ "$version" =~ ^(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)$ ]]
[[ "$version_code" =~ ^[1-9][0-9]*$ ]]
test -s "fastlane/metadata/android/en-US/changelogs/$version_code.txt"
tag="v$version"

if [[ "$GITHUB_EVENT_NAME" == push ]]; then
    [[ "$GITHUB_REF" == "refs/tags/$tag" ]] || {
        echo "::error::Expected tag $tag for Android version $version."
        exit 1
    }
    for workflow in lint.yml tests.yml e2e.yml android-editions.yml ksu.yml; do
        run=$(gh run list --workflow "$workflow" --commit "$source_sha" --event push \
            --branch main --status success --json url --jq '.[0].url // empty')
        if [[ -z "$run" ]]; then
            echo "::error::$workflow has no successful main run for $source_sha."
            exit 1
        fi
        printf -- '- %s\n' "$run" >> "$GITHUB_STEP_SUMMARY"
    done
elif [[ "$GITHUB_REF" != refs/heads/main ]]; then
    echo '::error::Run the signing preview from the main workflow.'
    exit 1
fi

{
    printf 'source=%s\n' "$source_sha"
    printf 'version=%s\n' "$version"
    printf 'version_code=%s\n' "$version_code"
    printf 'tag=%s\n' "$tag"
} >> "$GITHUB_OUTPUT"
