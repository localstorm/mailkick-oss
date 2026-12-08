#!/bin/sh

# busybox ash has no 'source' builtin - the POSIX dot is required here.
. /credentials.sh

java -jar /app.jar
