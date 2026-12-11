# ResearchZosho as a service in a container: the released tarball on a Java runtime, the library and the
# settings on volumes, the pages and the MCP endpoint on 4649.
#
#   docker build -f packaging/docker/Dockerfile --build-arg VERSION=0.1.6 -t ghcr.io/wyrdsekai/researchzosho:0.1.6 dist
#     (the build context holds researchzosho-<VERSION>.tar.gz — the release-build output, or the GitHub release asset)
#   docker run -d -p 127.0.0.1:4649:4649 -v $PWD/library:/library -v $PWD/config:/config \
#       -e RESEARCHZOSHO_DRIVE=http://host.docker.internal:8080 ghcr.io/wyrdsekai/researchzosho:0.1.6
#   docker run -i --rm -v $PWD/library:/library ghcr.io/wyrdsekai/researchzosho:0.1.6 mcp   # the MCP server over stdio
#
# The model server is not in here: name it with RESEARCHZOSHO_DRIVE (and the embedder with RESEARCHZOSHO_EMBED).
# docker-compose.yml at the repository root runs this beside a Text Embeddings Inference container.
FROM eclipse-temurin:21-jre-noble
ARG VERSION
LABEL org.opencontainers.image.title="ResearchZosho" \
      org.opencontainers.image.description="A research librarian for the rest of us" \
      org.opencontainers.image.source="https://github.com/Wyrdsekai/researchzosho" \
      org.opencontainers.image.url="https://researchzosho.org" \
      org.opencontainers.image.licenses="Apache-2.0" \
      org.opencontainers.image.version="${VERSION}" \
      io.modelcontextprotocol.server.name="io.github.Wyrdsekai/researchzosho"
# poppler for PDFs (the library uses pdftotext when it is there); curl and tar for `update` and the tests
RUN apt-get update && apt-get install -y --no-install-recommends poppler-utils curl ca-certificates tar \
    && rm -rf /var/lib/apt/lists/*
# the Docker client alone, which an account service runs its libraries' containers with, through the proxy its setup puts beside it
# (researchzosho accounts setup public); a library's own container has no socket and no network, so it can reach no Docker
ARG DOCKER_CLI=27.5.1
RUN curl -fsSL "https://download.docker.com/linux/static/stable/$(uname -m)/docker-${DOCKER_CLI}.tgz" | tar xz -C /usr/local/bin --strip-components=1 docker/docker \
    && docker --version
COPY researchzosho-${VERSION}.tar.gz /tmp/
RUN tar xzf /tmp/researchzosho-${VERSION}.tar.gz -C /opt && rm /tmp/researchzosho-${VERSION}.tar.gz \
    && ln -s /opt/researchzosho/bin/researchzosho /usr/local/bin/researchzosho \
    && ln -s /opt/researchzosho/bin/zosho /usr/local/bin/zosho
COPY entrypoint.sh /usr/local/bin/researchzosho-entrypoint
RUN chmod +x /usr/local/bin/researchzosho-entrypoint
# the settings file and the settings folder (the month's paid searches, the helpers' secret, the update's state, the caches) both on
# the /config volume, so a container recreated or moved to another server keeps them; and no heavy helper on the node itself (the image
# has neither Python nor Docker, so LaBSE and MetricX-24 could not be set up here): a checked translation scores on a helpers machine,
# named in the library's settings (helpers, helpers_secret), as docs/CLOUD.md says
# The check for a newer version, and the install count (0.8.8). ResearchZosho checks researchzosho.org for a newer version
# once a day (sooner only to try again after a check that failed), with the version it runs and the system (such as Linux
# on x64); when the site does not answer, and once a week, GitHub as well. When it is installed, when it updates, and once a
# month after that, the check to researchzosho.org also sends a random id made for this install (kept in
# /config/home/install-id), from the container's first check, at most once a day. The site keeps the id with the country;
# its web server's log holds a shortened address, enough for the country, for 14 days. The count tells which versions and systems to keep supporting, how fast a
# fix reaches people, and which languages and countries' sources to work on. Nothing from a library is sent. To turn the
# count off: docker run -e DO_NOT_TRACK=1 … from the first start, or researchzosho settings set install_count off inside the container.
# What is kept, and for how long: https://researchzosho.org/privacy.html. A container is an install nobody watches, so this
# image says the notice in its documents (here) and in the first lines it writes when it starts: RESEARCHZOSHO_NOTICE=image.
ENV RESEARCHZOSHO_LIBRARY=/library \
    RESEARCHZOSHO_CONFIG=/config/config \
    RESEARCHZOSHO_HOME=/config/home \
    RESEARCHZOSHO_LOCAL_HELPERS=off \
    RESEARCHZOSHO_NOTICE=image
VOLUME ["/library", "/config"]
EXPOSE 4649
ENTRYPOINT ["researchzosho-entrypoint"]
CMD ["serve", "--host", "0.0.0.0", "--port", "4649"]
