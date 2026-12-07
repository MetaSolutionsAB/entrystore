# AGENTS.md

This file provides guidance to AI coding agents when working with code in this repository.

## Project Overview

EntryStore is the reference implementation of the Resource and Metadata Management Model (ReM3) - a Linked Data framework for managing resources and their metadata using "entries". Built with Java 25, RDF4J, and Solr. The REST layer uses Spring Boot 4.1 (Jetty 12).

## Build & Test

**Always use `./mvnw clean`** — stale artifacts from other branches cause subtle failures.

Maven is supplied by the Maven Wrapper (`./mvnw` / `mvnw.cmd`), pinned to 3.9.16 — no system Maven install required. **Java 25 required** — Lombok annotation processing is configured explicitly via `annotationProcessorPaths` (required since JDK 23+).

```bash
./mvnw clean install                                                # full build: unit + integration tests
./mvnw clean install -Dmaven.test.skip=true                         # quick build without tests (or: ./build.sh clean)
./mvnw clean install -pl core/core-impl                             # single module
./mvnw clean install -pl modules/rest/spring-boot -am -DskipTests   # single module plus its dependencies
./mvnw clean test                                                   # unit tests only (one class: -Dtest=EntryImplTest)
./mvnw clean verify -pl modules/rest/integration-test               # integration tests only (one class: -Dit.test=ProxyIT)
```

**Test structure:**
- Unit tests: `src/test/java/` with `*Test.java` pattern (JUnit 5)
- Integration tests: `modules/rest/integration-test/src/test/groovy/` with `*IT.groovy` pattern (Groovy/Spock)
- ITs extend `BaseSpec` which starts a Solr Testcontainer and the Spring Boot app on port 8181 (shared across all test classes)
- ITs that own their own Spring Boot lifecycle (start the app with non-default args) extend `KeycloakBaseSpec` — which adds a shared Keycloak testcontainer — and use a `Zzz*` class-name prefix so Failsafe's alphabetical `runOrder` schedules them after all shared-app ITs (see `ZzzSamlLoginIT`, `ZzzCasLoginIT`)
- `BaseSpec` also starts a shared **WireMock** server (dynamic port) for stubbing external HTTP services so ITs never depend on a live network. Today it stubs the reCAPTCHA `siteverify` endpoint with an always-success response; it requires corresponding `entrystore.auth.recaptcha.url` to be injected into the Spring Boot app via command-line args. `entrystore.rowstore.url` is injected the same way (`{wiremock}/rowstore`); `RowStoreTransformIT` registers its RowStore stubs per test.
- IT config: `modules/rest/integration-test/src/test/resources/entrystore-it.properties`
- IT Spring config: `modules/rest/integration-test/src/test/resources/application.yaml` (imports entrystore-it.properties)
- Test HTTP client: `EntryStoreClient.groovy` — uses raw `HttpURLConnection`, cookie-based auth, `asUser=''` for guest

## Architecture

```
entrystore/
├── core/
│   ├── core-api/              # Interface definitions (Entry, Context, PrincipalManager, etc.)
│   └── core-impl/             # Implementations using RDF4J for storage
├── modules/
│   ├── rest/
│   │   ├── spring-boot/       # Spring Boot REST layer (active development)
│   │   └── integration-test/  # Groovy/Spock integration tests (Testcontainers)
│   ├── harvesting/            # OAI-PMH harvesting
│   ├── transforms/            # Data format transformations
│   └── benchmark/             # Benchmarks
├── solr/conf/                 # Solr configset: used by the ITs, shipped in the image at /srv/entrystore/solr/conf
└── templates/                 # HTML/CSS templates
```

**Domain model:** Entry = Resource + Metadata (RDF graphs), organized into Contexts. EntryType: Local, Link, Reference, LinkReference. GraphType: None, Context, List, User, Group, etc. Key managers: RepositoryManager, PrincipalManager (users/groups/auth), ContextManager.

**URI conventions:**
- Each Entry has three distinct URIs: entry URI (`{base}/{ctx}/entry/{id}`), resource URI (`{base}/{ctx}/resource/{id}`), and metadata URI (`{base}/{ctx}/metadata/{id}`). The resource URI is only the default for a Local entry: Link/Reference entries and Local entries of graph type None can be renamed, so read it from the entry, never derive it from the id
- A **principal's URI** (used in ACLs) is the **resource** URI of their entry, not the entry URI. Example: guest user URI = `{baseUrl}/_principals/resource/_guest` (not `_principals/entry/_guest`)
- A **context's resource URI** is `{baseUrl}/{contextId}` (the context itself), not `{baseUrl}/_contexts/resource/{contextId}`
- ACL triples use `es:read`/`es:write` predicates with the principal's resource URI as the object, and the entry's metadata/resource URI as the subject (e.g., `<metadataURI> es:read <principalResourceURI>` grants ReadMetadata)
- `Context.getByEntryURI` answers only for that context's own entries; use `ContextManager.getEntry` for a repository-wide lookup. `ContextManager.getEntry` checks ReadMetadata on the entry (as `checkAuthenticatedUserAuthorized`), `Context.getByEntryURI` does not; core bookkeeping on entries the user may not read (inverse relations) uses `ContextManagerImpl.getEntryIgnoreACL`

### Spring Boot Module (`modules/rest/spring-boot/`)

```
springboot/
├── configuration/         # App config, MVC config, content negotiation, SAML, @ConfigurationProperties records
├── controller/            # REST controllers + AppExceptionHandler (@ControllerAdvice)
├── filter/                # Servlet filters (cache control, JSONP, logging, CSRF cookie, auth) and MVC interceptors
├── model/
│   ├── api/               # Request/response records (e.g., GetEntryResponse, ErrorResponse) + converter/ (MVC Converters)
│   ├── auth/              # Auth-related models
│   ├── dto/               # Internal DTOs (e.g., ProxyResponse, QueryResultsDto)
│   ├── exception/         # Custom exception classes (BadRequestException, ForbiddenException, etc.)
│   └── serializer/        # Custom JSON serializers
├── security/              # Spring Security config, SAML/OIDC/CAS handlers, UserDetailsService, SSRF guards
├── service/               # Business logic services (incl. ResourceSerializationService)
└── util/                  # Utility classes
```

**Key patterns:**
- Spring Boot **4.1** (`spring-boot-starter-parent` version in root `pom.xml`) on embedded Jetty 12 (`spring-boot-starter-jetty`), not Tomcat. Verify APIs against Boot 4.1, not Boot 3.x — 4.x relocated/renamed packages. Prefer `RestClient` over the deprecated `RestTemplate`.
- Controllers: `@RestController` + `@RequiredArgsConstructor` (Lombok) + `@Operation` (Swagger)
- Services: `@Slf4j` + `@Service` + `@RequiredArgsConstructor`
- Read config via Spring Boot mechanisms (`@Value("${prop:default}")` or `@ConfigurationProperties`). The REST layer must not inject the legacy `Config` bean or read `repositoryManager.getConfiguration()`; that bean exists only for core.
- Property keys in annotations (`@Value`, `@ConditionalOnBooleanConfig`, `@ConditionalOnProperty`) are string literals, not `Settings` constants — Spring Boot style, and the key stays greppable from `entrystore.properties`.
- Indexed list settings (`key.1`, `key.2`, …) are read with `IndexedListSettings.read(environment, key)`, not bound as a `Map`: Spring's map binding alone reads the 5.x shapes (a bare value, which wins over indexed entries; a gap; `.0`; `.01`; a non-numeric suffix) differently from the 5.x `Config.getStringList`. Never modify property sources to fix a shape. Register every new such key in `IndexedListSettings.KEYS` so its 5.x shapes are reported at startup.
- Renamed 5.x keys are translated at startup by `LegacyPropertyTranslator` into a lowest-precedence property source, so an explicitly set 6.x key wins; add a future rename there. `LegacyPropertyKeyDetector` only warns about keys removed without a replacement.
- The Spring Security registration of a SAML IdP is derived from its `entrystore.auth.saml.*` keys by `SsoRegistrationProperties`, into a lowest-precedence property source, so a `spring.security.saml2.*` key overrides only the value it names. A new SSO protocol setting gets an `entrystore.auth.*` key there; don't document a `spring.security.*` key as the way to configure it.
- `@ConfigurationProperties` records must declare only the canonical constructor — a second constructor silently makes nested binding return empty values (no error).
- Config: `application.yaml` imports `entrystore.properties` via `spring.config.import`, read as UTF-8 through the `[encoding=utf-8]` hint (Spring Boot reads `.properties` as ISO-8859-1 without it) — every `entrystore.*` key is bound to the Spring `Environment` and is readable via `@Value`, `@ConfigurationProperties`, and `@ConditionalOnProperty`, not only via the legacy `Config` wrapper
- JSON: Jackson 3 — use `tools.jackson.*` (not `com.fasterxml.jackson.*`); annotations stay in `com.fasterxml.jackson.annotation.*` **except** `@JsonSerialize`/`@JsonDeserialize` (`tools.jackson.databind.annotation.*`). Custom serializers extend `ValueSerializer`/`ValueDeserializer`; mappers are immutable (`JsonMapper.builder()...build()`).
- Caches: build a Caffeine cache in the owning bean and expose it through `CaffeineCacheSource`, which registers it with the `CacheManager` so it is listed under `/management/caches`. The REST layer does not use `@EnableCaching` or `@Cacheable`: its caches need atomic compute or get-and-remove, per-entry expiry, or loader dedup with null-not-stored, none of which the Spring `Cache` API expresses (evaluated in ENTRYSTORE-1036). Bound a cache whose entries are each written once on an anonymous path, such as a login start, with `OldestFirstBoundedCache`, not `maximumSize`, whose frequency-based admission evicts each new entry within seconds under a flood (except `signup-tokens`, which keeps `maximumWeight`, as its entries vary in size and `OldestFirstBoundedCache` caps entries, not bytes). A size-capped cache written on an anonymous path should report capacity eviction through `CapacityEvictionWarning`; today the SAML/OIDC request repositories, the SAML/OIDC auth-state caches and `signup-tokens` do, while `FixedWindowRateLimiter`, the two `LoginAttemptService` caches and `CachingPasswordEncoder` do not yet. Core-layer caches such as the user-to-groups cache in `PrincipalManagerImpl` are invalidated inline or through a `RepositoryListener` and are not listed under `/management/caches`.
- Request parameters before the handler: a servlet filter, a Spring Security request matcher or handler, or a `HandlerInterceptor` must not call `request.getParameter*` unless it first matched a path that takes no upload. Reading any parameter makes Jetty parse a multipart body, writing the whole upload to temporary files before the access check. Read flags with `HttpUtil.getQueryParameter` instead. Only handlers marked `@AcceptsMultipart` may read a multipart body, after their access check (see `MultipartRequestFilter`).
- A body bound by a message converter (`@RequestBody`, `HttpEntity`) is read during argument resolution, before the handler's access check. `RequestBodySizeLimiter` caps it at `entrystore.data.max-resource-size`, or at the handler's `@MaxRequestBodySize`; don't add an in-method size check for it. A handler that must check access on the entry before it reads an RDF or raw body into memory takes the body unopened and reads it after that check with `HttpUtil.readWithin` (`GraphUtil.readGraph` for RDF), within `MaxResourceSize`; a binary upload is streamed within `entrystore.data.max-file-size` instead.
- Session identity: a session id or `auth_token` cookie value never goes into a response body, a header other than the session cookie's `Set-Cookie`, a redirect or a log line. Name a session by its `SessionHandle`, as `/auth/tokens` does. A request that `IgnoreAuthFilter.isRequested` matches (`?ignoreAuth`, or a `?callback` GET on any path while `entrystore.jsonp` is on) is served as guest whatever cookie or credentials it carries, and must not touch the caller's session or get a `Set-Cookie`: `IgnoreAuthHandlerCustomizer` removes its session cookie and `Authorization` header before Jetty resolves the session, and the filters that check `isRequested` are the second line. The exceptions are `POST /auth/logout`, which keeps its credentials so that it ends the session and expires the cookie, and a login request (`POST /auth/cookie`, an SSO callback), which starts a new session. Every login and the anonymous authentication record their details with `ClientAddressDetailsSource`, and `SessionIdLogFilter` holds the categories in its `FLOORS`, all of Jetty among them, to a lowest level, whatever level is configured or set through `/management/loggers`, except while Log4j replaces its configuration, until `SessionIdLogFilterInstaller` installs it again. Code that goes on as though an ended session were absent catches only what `SessionIdExceptions.foundIn` recognises and rethrows anything else, except `SessionContextRepository`, `ReloadUserPropertiesFilter` and `SsoSessionInfos.refresh`, which still catch every `IllegalStateException`; no code logs a recognised exception.

**REST routes** (one controller per route family in `controller/`):
`/{context-id}` (the context itself, plus `/{context-id}/export`, `/{context-id}/import`), `/{context-id}/entry/{entry-id}`, `/{context-id}/resource/{entry-id}`, `/{context-id}/metadata/{entry-id}`, `/{context-id}/relations/{entry-id}`, `/{context-id}/merge`, `/{context-id}/execute`, `/search`, `/sparql`, `/lookup`, `/proxy` (each of `/sparql`, `/lookup`, `/proxy` also exists context-scoped, e.g. `/{context-id}/proxy`), `/message`, `/echo`, `/validator`, `/_principals/groups`, `/auth/*`, `/management/*`

**Spring bean dependency rules:**
- **Avoid and verify that no circular bean dependencies are introduced.** A `@Configuration` class is a wiring spec, not an actor — if it needs to do something beyond constructing objects, that logic belongs in a separate `@Service` or `@Component`. A common violation: a `@Configuration` class injecting a bean it itself produces (via constructor / `@RequiredArgsConstructor`), creating a self-referencing cycle that prevents startup.

### Solr configset (`solr/conf/`)

- A change to how a field is stored in the index (adding `docValues`, or changing a field type's `class`) is rejected by Lucene on an existing index, even after all documents are deleted. The startup reindex only deletes documents and the startup schema check passes, so Solr rejects every document and the version markers are still written, which leaves an empty index. Such a change needs a `Deployment note:` (see Git Conventions): empty the index before the upgrade (dedicated: the core's data directory; cluster: `ecli solr-collection-rotate`). Analyzer changes don't need this; they take effect with the next reindex.
- `SolrReadAccessFilter` restricts every search by a caller who isn't an admin, using same-core joins (single-shard cores only). It evaluates `PrincipalManagerImpl.checkAuthenticatedUserAuthorized` in Solr; `RelatedMetadataAccess` applies the same rule to what the indexer copies into `related.*`. Keep the three in sync. A new field written for it goes into `SolrSearchIndex.REQUIRED_SCHEMA_FIELDS`, which the startup schema check requires.
- Clients query the `text_ngram` fields through entrystore.js. It splits a search term on whitespace into one AND clause per word, cuts each word to 15 characters, and appends `*` to words shorter than 3 characters. Facets on `metadata.predicate.literal.*` are rewritten to `literal_s.*` (5.x and 6.x). Check analyzer changes against these query shapes.
- Clients filter by context type with a query-time join, in `query` or `filterQuery`: `filter({!join from=resource to=context score=none v='graphType:Context AND rdfType:("<type URI>" OR "<type URI>")'})`. It relies on a context entry's `resource` being the `context` of its entries, on only context entries (Local entries of `_contexts`) being indexed with `graphType:Context`, on `resource` and `context` keeping docValues, on `graphType` and `rdfType` staying indexed `string` fields, and on single-shard collections. `SearchIT` and `SolrSearchInputValidatorTest` pin it.

## Code Style

**Use Java 25 features** when writing new code or refactoring. Prefer modern idioms (records, sealed classes, pattern matching for `instanceof` and `switch`, text blocks, enhanced `switch` expressions, virtual threads, sequenced collections, scoped values) over legacy patterns equivalent to them.

**Prefer Lombok annotations over hand-written boilerplate.**
Reach for the annotation first; only write the expansion manually when Lombok can't express the intent.

**Comments explain why, not what.** Put the explanation in the class or method Javadoc — contract, caller obligations, non-obvious constraints. Inline line comments only where the code itself is controversial (a deliberate fail-open, a lock/transaction subtlety, a workaround), and then 1 line, 2 at most. Decision history, alternatives rejected, and issue background belong in the commit message or the JIRA issue, not in the source.

**Keep all prose as short as it can be while still saying why** — commit messages, PR descriptions, CHANGELOG entries, JIRA issues, Javadoc and comments alike. State the change and its reason; leave out narration, restated code, and history that git already holds.

Formatting is IntelliJ-based, defined in `.editorconfig` (with `ij_*` properties) and `.idea/codeStyles/`. No Eclipse formatter is used.

From `.editorconfig`:
- Java/Groovy/XML: tabs for indentation
- JSON/YAML: 2-space indent
- Default: 4-space indent
- Max line length: 120
- Continuation indent: 8 spaces (Java), 4 spaces (Groovy)
- Avoid wildcard imports (import-on-demand threshold set to 99)

**License header:** All Java and Groovy source files must include an Apache 2.0 license header. When editing a file, ensure the header is present and that the year range is current (ends with the current year). Use the current year from `date +%Y`. Format:
```java
/*
 * Copyright (c) 2007-YYYY MetaSolutions AB
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * [include the standard Apache 2.0 boilerplate text — copy verbatim from any existing source file in this repo for the canonical wording]
 */
```

## Testing Guidelines

- **No tautological tests.** Every test must validate real behaviour, not assertions over values the test itself set up via mocks. A test that only verifies mocked return values proves nothing.
- **Keep tests DAMP** (Descriptive And Meaningful Phrases). Default to one `@Test` (or Spock `def`) per case so each test reads as a complete recipe; helper methods in a `given:` block or a test setup are allowed. This is not a hard rule: a `@ParameterizedTest` / `@CsvSource` / `@MethodSource` (JUnit) or `where:` table (Spock) is fine — and preferred — when **at least 4** structurally-identical cases share the exact same `when:`/`then:` shape and only the inputs/expected outputs vary. Keep a descriptive `name = "{0}"` template (or equivalent display names) so each row still documents itself.

## Exception Conventions (Spring Boot REST Layer)

- **Never throw `org.entrystore.AuthorizationException` directly from the Spring Boot REST layer** (controllers or services in `modules/rest/spring-boot/`). `AuthorizationException` belongs to the core layer and should only be thrown by core code (e.g., `PrincipalManager.checkAuthenticatedUserAuthorized()`).
- In the REST layer, use the application-specific exceptions from `org.entrystore.rest.springboot.model.exception.*`:
  - `ForbiddenException` — for explicit policy denials (returns 401 with `"error": "Not authorized"` for anonymous users, 403 for authenticated users via `AppExceptionHandler`).
  - `BadRequestException` — for invalid input (400)
  - `EntityNotFoundException` — for missing resources (404)
  - `CustomResponseException` — for any other HTTP status (e.g., 504 Gateway Timeout)
- `AuthorizationException` thrown by core code (e.g., from `PrincipalManager`, `ContextImpl`) is handled by `AppExceptionHandler` and does not need to be caught/re-thrown in the REST layer. Anonymous callers get **401**, authenticated callers **403**, both with `"error": "Not authorized"` (the 5.x body, which EntryScape matches).
- **Never throw application exceptions from servlet filters.** `AppExceptionHandler` (`@ControllerAdvice`) only catches exceptions from controllers — filters run before the DispatcherServlet. Instead, write the error response directly: `response.setStatus(...)`, `response.setContentType(...)`, `response.getWriter().write(...)`, then `return` (do not call `filterChain.doFilter`). MVC interceptors (`HandlerInterceptor`) run inside the DispatcherServlet, so they may throw them.
- **Don't leak internal details in exception messages.** `AppExceptionHandler` returns `ex.getMessage()` to the client for custom exceptions in `org.entrystore.rest.springboot.model.exception.*` (e.g. `BadRequestException`, `EntityNotFoundException`, `ForbiddenException`, `CustomResponseException`). Keep these messages user-facing. Never include `e.getMessage()` from third-party libraries (RDF4J, Jackson, Spring internals) in exceptions thrown to the client — use a generic message and preserve the original cause via the `(String, Throwable)` constructor for server-side debugging.
- **Don't log before throwing exceptions handled by `AppExceptionHandler`.** The handler already logs everything it handles. Exception: add an explicit `log.error` / `log.warn` when the specific exception handler logs that exception at a lower level and the underlying event should be visible in the logs.
- **Use `HttpUtil.setLastModifiedAndETag(HttpHeaders, Date)`** to set Last-Modified and ETag response headers. For `ResponseEntity.HeadersBuilder` contexts (e.g., 204 No Content), use `HttpUtil.updateResponseWithModificationDateAndETag()` which delegates to the same logic. Do not set these headers manually.

## CI/CD

Bitbucket Pipelines (`bitbucket-pipelines.yml`) with Eclipse Temurin 25, building via `./mvnw`. Integration tests use Docker (TestContainers with `TESTCONTAINERS_RYUK_DISABLED=true`).

The Build step runs on `metasolutions/jdk-temurin-ci:25` (`docker/ci/Dockerfile`), which the `ci-image` custom pipeline rebuilds and pushes weekly on a Bitbucket schedule on `develop`. A tool the build needs goes into that Dockerfile, not into an apt line in a step, and reaches the build once `ci-image` has pushed it.

## Running EntryStore

```bash
# Build the executable jar (version from VERSION.txt, e.g. 6.0-SNAPSHOT)
./mvnw clean package -DskipTests

# Run (-exec classifier is the executable fat jar)
java -jar modules/rest/spring-boot/target/entrystore-rest-spring-boot-*-exec.jar
```

**Configuration:** The app imports `entrystore.properties` (UTF-8) from the working directory via `spring.config.import` in `application.yaml`. The import is not optional, so the app does not start without the file. Ways to provide config:

1. **Properties file** — place `entrystore.properties` in the working directory
2. **Docker image only: `ENTRYSTORE_CONFIG_URI`** — `docker/docker-entrypoint.sh` downloads (`https://`) or copies (`file://`) the file to `/srv/entrystore/entrystore.properties` before starting; `http://` and other schemes abort startup. The jar itself does not read this variable.
3. **CLI args** — override individual properties: `--entrystore.solr.url=http://... --server.port=8080`

Example config: `modules/rest/spring-boot/src/main/resources/entrystore.properties_example`

**Default port:** 8080 (production), 8181 (integration tests)

**Data directories** (configure paths in `entrystore.properties`):

| Property | Default | Content |
|---|---|---|
| `entrystore.repository.store.path` | - | RDF triple store |
| `entrystore.data.folder` | - | Uploaded files |
| `entrystore.solr.url` | - | Solr URL (external) or index path |
| `entrystore.backup.folder` | - | Backups |

**Key properties:** `entrystore.baseurl.folder`, `entrystore.repository.store.type` (memory/native/http/sparql), `entrystore.repository.store.path`, `entrystore.data.folder`, `entrystore.solr`, `entrystore.auth.*`, `entrystore.cors`

**JVM tuning:** use `JAVA_TOOL_OPTIONS` env var (e.g., `JAVA_TOOL_OPTIONS="-Xmx2g -Xms512m"`)

## Git Conventions

- **PR target branch:** `develop`. Fixes for a release being stabilised target its `release/*` branch, which is merged back into `develop`; 5.x fixes target `develop-5.x`
- Commit messages reference JIRA issues: `ENTRYSTORE-####: Description`
- Do not edit `CHANGELOG.md` in a branch or PR for a JIRA issue that targets `develop`: it is updated on the `release/*` branch. A JIRA-issue PR that targets `release/*` adds its own entry
- A PR into `develop` that adds, renames or removes a config key, changes a key's default or accepted values, changes an HTTP status, header or response body, or needs an operator step before or after the upgrade (Solr index, reverse proxy, templates, `ecli`) puts a note for the release CHANGELOG in its description and in a JIRA comment, starting with `Config note:`, `Behaviour note:`, `Deployment note:` or `Upgrade note:`
- Do not include AI/agent attribution in commit messages (no Co-Authored-By or similar)
- Issue tracker: https://metasolutions.atlassian.net/browse/ENTRYSTORE-*
- **JIRA priorities:** Blocker, Critical, Major, Minor, Trivial

## Model Compatibility

This project targets the latest available models of whichever coding agent is in use — no pinned version. Write prompt content (agents, skills, instruction files) to be safe under the most literal instruction interpretation, so it works unchanged across model upgrades:

- Use inspectable predicates (file-pattern matches, regex, explicit enum lists) instead of vague adjectives like "relevant" or "appropriate"
- State subagent-launch rules explicitly (which agents, one launch call each, all in the same turn)
- Avoid `etc.`, open-ended `...`, and trailing ellipses in instruction text
- Replace `...` in output templates with `[repeat per X]` directives
- When stating an absolute rule (`always`, `never`), co-locate the concrete exception if one exists, rather than contradicting it in a later paragraph
