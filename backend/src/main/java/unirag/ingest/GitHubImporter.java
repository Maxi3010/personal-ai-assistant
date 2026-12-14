package unirag.ingest;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatusCode;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import unirag.UniRagProperties.Source;

/**
 * Imports a GitHub user's profile and the README of each own repository (forks and code are skipped).
 * Without a token only public repositories are visible; with {@code GITHUB_TOKEN} private ones too.
 * Every run replaces the previous GitHub passages of that user.
 */
@Service
public class GitHubImporter {

    private static final Logger log = LoggerFactory.getLogger(GitHubImporter.class);
    private static final int MIN_CHARS = 40;

    /** Result of one import. */
    public record Result(int repos, int chunks, List<String> errors) {}

    private final VectorStore vectorStore;
    private final RestClient http;
    private final JsonMapper json = JsonMapper.builder().build();
    private final boolean withToken;

    @Autowired
    public GitHubImporter(VectorStore vectorStore, @Value("${GITHUB_TOKEN:}") String token) {
        this(vectorStore, RestClient.builder(), "https://api.github.com", token);
    }

    GitHubImporter(VectorStore vectorStore, RestClient.Builder builder, String baseUrl, String token) {
        this.vectorStore = vectorStore;
        this.withToken = token != null && !token.isBlank();
        builder.baseUrl(baseUrl)
                .defaultHeader("Accept", "application/vnd.github+json")
                .defaultHeader("X-GitHub-Api-Version", "2022-11-28")
                .defaultHeader("User-Agent", "personal-assistant");
        if (withToken) {
            builder.defaultHeader("Authorization", "Bearer " + token.strip());
        }
        this.http = builder.build();
    }

    public Result importUser(Source source) {
        String user = source.github().strip();
        List<String> errors = new ArrayList<>();
        List<Document> docs = new ArrayList<>();

        JsonNode profile = get("/users/{user}", user);
        docs.addAll(chunks(source, user, "profile", "GitHub-Profil " + user, profile.path("html_url").asString(""),
                profileText(profile)));

        List<JsonNode> repos = new ArrayList<>();
        // With a token, /user/repos also lists private repositories (only if the token belongs to this user).
        JsonNode list = withToken
                ? get("/user/repos?affiliation=owner&per_page=100&sort=updated")
                : get("/users/{user}/repos?type=owner&per_page=100&sort=updated", user);
        for (JsonNode r : list) {
            if (!r.path("fork").asBoolean(false) && user.equalsIgnoreCase(r.path("owner").path("login").asString(""))) {
                repos.add(r);
            }
        }
        for (JsonNode r : repos) {
            String full = r.path("full_name").asString();
            try {
                String readme = http.get().uri("/repos/{owner}/{repo}/readme",
                                r.path("owner").path("login").asString(), r.path("name").asString())
                        .header("Accept", "application/vnd.github.raw+json")
                        .retrieve().body(String.class);
                docs.addAll(chunks(source, user, full, r.path("name").asString(), r.path("html_url").asString(""),
                        repoHeader(r) + "\n\n" + (readme == null ? "" : readme)));
            } catch (HttpClientErrorException.NotFound e) {
                docs.addAll(chunks(source, user, full, r.path("name").asString(), r.path("html_url").asString(""),
                        repoHeader(r)));                     // no README: still list the repository
            } catch (RuntimeException e) {
                errors.add(full + ": " + e.getMessage());
            }
        }

        vectorStore.delete("github_user == '" + user.replace("'", "") + "'");
        for (int i = 0; i < docs.size(); i += 64) {
            vectorStore.add(docs.subList(i, Math.min(i + 64, docs.size())));
        }
        log.info("GitHub {}: {} repositories, {} passages", user, repos.size(), docs.size());
        return new Result(repos.size(), docs.size(), errors);
    }

    private JsonNode get(String uri, Object... vars) {
        String body = http.get().uri(uri, vars).retrieve()
                .onStatus(HttpStatusCode::isError, (req, res) -> {
                    throw new IllegalStateException("GitHub " + res.getStatusCode() + " for " + req.getURI());
                })
                .body(String.class);
        return json.readTree(body == null ? "null" : body);
    }

    static String profileText(JsonNode p) {
        StringBuilder sb = new StringBuilder("GitHub-Profil von ").append(p.path("login").asString(""));
        appendField(sb, "Name", p.path("name"));
        appendField(sb, "Bio", p.path("bio"));
        appendField(sb, "Firma", p.path("company"));
        appendField(sb, "Ort", p.path("location"));
        appendField(sb, "Website", p.path("blog"));
        appendField(sb, "Öffentliche Repositories", p.path("public_repos"));
        appendField(sb, "Profil", p.path("html_url"));
        return sb.toString();
    }

    static String repoHeader(JsonNode r) {
        StringBuilder sb = new StringBuilder("GitHub-Repository ").append(r.path("full_name").asString(""));
        sb.append(r.path("private").asBoolean(false) ? " (privat)" : " (öffentlich)");
        appendField(sb, "Beschreibung", r.path("description"));
        appendField(sb, "Sprache", r.path("language"));
        JsonNode topics = r.path("topics");
        if (topics.isArray() && !topics.isEmpty()) {
            List<String> t = new ArrayList<>();
            topics.forEach(x -> t.add(x.asString()));
            sb.append("\nThemen: ").append(String.join(", ", t));
        }
        appendField(sb, "Zuletzt geändert", r.path("pushed_at"));
        appendField(sb, "Link", r.path("html_url"));
        return sb.toString();
    }

    private static void appendField(StringBuilder sb, String label, JsonNode v) {
        if (v != null && !v.isNull() && !v.isMissingNode() && !v.asString("").isBlank()) {
            sb.append('\n').append(label).append(": ").append(v.asString());
        }
    }

    private List<Document> chunks(Source source, String user, String key, String title, String url, String text) {
        List<Document> out = new ArrayList<>();
        for (DocumentExtractor.Chunk c : DocumentExtractor.sections(text, "Abschnitt")) {
            String t = IngestionService.normalizeWhitespace(c.text());
            if (t.length() < MIN_CHARS) {
                continue;
            }
            Map<String, Object> meta = new HashMap<>();
            meta.put("doc_id", "github:" + key);
            meta.put("github_user", user);
            meta.put("file", title);
            meta.put("path", "github/" + key);
            meta.put("course", source.course());
            meta.put("collection", source.collection());
            meta.put("semester", "");
            meta.put("unit", c.unit());
            meta.put("page", c.number());
            meta.put("page_end", c.numberEnd());
            if (!url.isBlank()) {
                meta.put("url", url);
            }
            String id = UUID.nameUUIDFromBytes(("github:" + key + "#" + c.number()).getBytes(StandardCharsets.UTF_8))
                    .toString();
            out.add(Document.builder().id(id).text(t).metadata(meta).build());
        }
        return out;
    }
}
