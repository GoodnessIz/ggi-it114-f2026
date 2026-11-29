#!/usr/bin/env bash
# ggi 11/25/2026 - Milestone 2: start the server or a client from the repository root
# Usage: ./run.sh server [port]    (default port 3000)
#        ./run.sh client
cd "$(dirname "$0")"
case "$1" in
    server)
        shift
        java Project.Server.Server "$@"
        ;;
    client)
        java Project.Client.Client
        ;;
    *)
        echo "Usage: ./run.sh server [port] | ./run.sh client"
        exit 1
        ;;
esac
