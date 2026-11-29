#!/usr/bin/env bash
# ggi 11/25/2026 - Milestone 2: compile the Project packages from the repository root
set -e
cd "$(dirname "$0")"
javac Project/Common/*.java Project/Server/*.java Project/Client/*.java
echo "Build complete"
