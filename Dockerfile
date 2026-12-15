# bifromq-otel as a files-only image, laid out as one pf4j plugin directory:
#
#   /plugin.properties        the pf4j descriptor (id, class, version)
#   /lib/bifromq-otel.jar     the shaded plugin jar
#
# Mount it (a Kubernetes image volume, or `docker run --mount type=image`) as one subfolder of the
# broker's plugins folder, e.g. /home/bifromq/plugins/bifromq-otel, so the official apache/bifromq
# image runs unmodified and other plugins can sit beside it. The jar alone (a release asset) also
# works dropped straight into a plugins folder: its manifest names the plugin too.
#
# The Java toolchain stays in the build stage; `mvn verify` there runs every test, so a red test
# fails the image build. `-C` fails the build on a downloaded artifact whose checksum does not
# match (Maven only warns by default). The build stage runs on the build host's own platform: the
# files are the same for every platform the image is published for.
#
#   docker buildx build --build-arg VERSION=1.2.3 -t bifromq-otel .
#   docker buildx build --build-arg VERSION=1.2.3 --target jar --output dist .   # the files alone
#   docker buildx build --build-context jar=dist -t bifromq-otel .   # an image of files built before
#
# The base is pinned by tag and digest. To refresh the digest (the multi-arch index digest):
#   docker buildx imagetools inspect maven:3.9-eclipse-temurin-17 --format '{{json .Manifest.Digest}}'
FROM --platform=$BUILDPLATFORM maven:3.9-eclipse-temurin-17@sha256:1a352420f7aba21f5ad08df31bab55f74c013fb491f1ae8ab1dd7ff9ed698584 AS build

WORKDIR /src
# Dependencies first, in a layer of their own that changes only with pom.xml or .mvn/: a build
# cache then skips the download. The local repository lives in the image layer (/deps), not a
# cache mount, so the layer carries it. .mvn/maven.config makes Maven retry a download that a
# repository refuses with 429 or 503. VERSION is declared after this step, so a new version does
# not redo the download.
COPY .mvn ./.mvn
COPY pom.xml ./
# go-offline misses the JUnit Platform provider, which surefire fetches only when tests run:
# fetch it too, at the pom's surefire.version.
RUN mvn -B -ntp -C -Dmaven.repo.local=/deps dependency:go-offline \
 && mvn -B -ntp -C -Dmaven.repo.local=/deps dependency:get \
      -Dartifact="org.apache.maven.surefire:surefire-junit-platform:$(mvn -B -q -Dmaven.repo.local=/deps help:evaluate -Dexpression=surefire.version -DforceStdout)"

ARG VERSION=0.0.0-SNAPSHOT
# LICENSE and NOTICE go into the jar's META-INF.
COPY LICENSE NOTICE ./
COPY src ./src
RUN mvn -B -ntp -C -Dmaven.repo.local=/deps -Drevision="$VERSION" verify \
 && mkdir /out \
 && cp target/bifromq-otel.jar "/out/bifromq-otel-$VERSION.jar" \
 && cp target/plugin/plugin.properties /out/plugin.properties

# The versioned jar and its descriptor, for `--target jar --output <dir>` (release assets).
FROM scratch AS jar
COPY --from=build /out/ /

# The image: the plugin directory, taken from the `jar` stage. A release's image passes the
# release's own files as that stage (`--build-context jar=dist`), so the image holds the very jar
# SHA256SUMS lists instead of a second build of it.
FROM scratch
COPY --from=jar /plugin.properties /plugin.properties
COPY --from=jar /bifromq-otel-*.jar /lib/bifromq-otel.jar
