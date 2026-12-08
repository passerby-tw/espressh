ARG GRAALVM_IMAGE=ghcr.io/graalvm/jdk-community:25i5-25.0.5.0.3-ol9
ARG MAVEN_PROFILES=

FROM ${GRAALVM_IMAGE} AS build
ARG MAVEN_PROFILES

RUN microdnf install -y maven \
    && microdnf clean all

WORKDIR /src
COPY pom.xml ./
COPY jvk-api/ ./jvk-api/
COPY core/ ./core/
COPY guest-bootstrap/ ./guest-bootstrap/
COPY jbox/ ./jbox/
COPY runtime/ ./runtime/
COPY dist/ ./dist/
RUN if [ -n "${MAVEN_PROFILES}" ]; then \
      mvn -B -ntp -P"${MAVEN_PROFILES}" package \
      && mkdir -p /out \
      && cp -a dist/target/espressh/. /out/; \
    else \
      mvn -B -ntp package \
      && mkdir -p /out \
      && cp runtime/target/espressh.jar /out/espressh.jar; \
    fi

FROM ${GRAALVM_IMAGE} AS runtime

RUN useradd --create-home --uid 1000 --user-group espressh \
    && mkdir -p /opt/espressh /workspace \
    && chown espressh:espressh /workspace

COPY --from=build /out/ /opt/espressh/
COPY LICENSE /opt/espressh/LICENSE

ENV HOME=/home/espressh
USER espressh
WORKDIR /workspace
ENTRYPOINT ["java", "-jar", "/opt/espressh/espressh.jar"]
