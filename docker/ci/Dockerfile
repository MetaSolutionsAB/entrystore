# Image of the Build step in bitbucket-pipelines.yml, rebuilt weekly by its ci-image custom pipeline, so that a build
# runs no apt-get. A tool the build needs goes here. The tag is the JDK major version: a JDK bump changes FROM, the tag
# pushed by ci-image and the Build step's image together.
FROM eclipse-temurin:25-jdk-noble

LABEL org.opencontainers.image.authors="devops@metasolutions.se"

# The Maven Wrapper (only-script) downloads Maven with curl and unpacks it with unzip; the smoke boot polls with curl.
RUN apt-get update &&\
    apt-get install -y --no-install-recommends unzip curl &&\
    rm -rf /var/lib/apt/lists/*
