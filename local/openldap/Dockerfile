# Directory server for the auth_ldap MTR suite. One slapd holds every directory the suite reads,
# because all tests of the suite take the server from the same host and port variables.
#
# The planetexpress data comes from the reference image. That image exists for linux/amd64 only,
# so only its files are copied and nothing of it runs. The final image builds on any platform.
FROM --platform=linux/amd64 ghcr.io/rroemhild/docker-test-openldap:v2.5.0@sha256:3470e15c60119a1c0392cc162cdce71edfb42b55affdc69da574012f956317cd AS planetexpress

FROM debian:bookworm-slim@sha256:e67eeead736ff7bbe258ef088bff683635c561b1fcfefad0806c1df4ab49ce0e

# libsasl2-modules carries the SCRAM-SHA-1 mechanism.
RUN apt-get update \
    && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends \
        slapd ldap-utils libsasl2-modules openssl ca-certificates \
    && rm -rf /var/lib/apt/lists/*

COPY --from=planetexpress /opt/openldap/bootstrap /opt/openldap/bootstrap
COPY example /opt/openldap/example
COPY perconatest /opt/openldap/perconatest
COPY setup-slapd /usr/local/bin/setup-slapd

# The configuration and the data are loaded at build time, so a container is ready as soon as
# slapd listens.
RUN bash /usr/local/bin/setup-slapd

EXPOSE 10389 10636

CMD ["/usr/sbin/slapd", "-h", "ldapi:/// ldap://0.0.0.0:10389 ldaps://0.0.0.0:10636", "-u", "openldap", "-g", "openldap", "-d", "256"]
