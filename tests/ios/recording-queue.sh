#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/../.."

# Run the recorder's file operations with a temporary app group and cache.
{
  cat tests/ios/RecordingQueue.swift
  sed -n '/^  func retrieveGlobalRecording(chunkId:/,/^  }$/ {
    /guard let appGroupId =/,/^    }$/d
    /let cachesURL = try fm.url(/,/^    )$/d
    p
  }' ios/NitroScreenRecorder.swift
} | swift -
