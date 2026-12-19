FROM docker.io/library/eclipse-temurin:25-jre-alpine

# apk upgrade pulls current openssl/zlib/busybox so the image scans clean;
# without it the Alpine base alone still carries known HIGH findings.
RUN apk upgrade --no-cache \
 && apk add --no-cache --upgrade 'busybox>=1.37.0-r33'

ADD download/mailkick-server-1.0.0-SNAPSHOT.jar /app.jar
ADD download/credentials.sh /
ADD download/launch.sh /
COPY download/ca-certs/ /ca-certs/

RUN chmod +x /launch.sh /credentials.sh

CMD ["/launch.sh"]
