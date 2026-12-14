package unirag.ingest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withResourceNotFound;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import unirag.UniRagProperties.Source;

class GitHubImporterTest {

    VectorStore store = mock(VectorStore.class);

    @Test
    void importsProfileAndReadmesButNoForks() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        var importer = new GitHubImporter(store, builder, "https://api.test", "");

        server.expect(requestTo("https://api.test/users/octo"))
                .andRespond(withSuccess("""
                        {"login":"octo","name":"Octo Cat","bio":"Builds assistants","html_url":"https://github.com/octo","public_repos":3}""",
                        MediaType.APPLICATION_JSON));
        server.expect(requestTo("https://api.test/users/octo/repos?type=owner&per_page=100&sort=updated"))
                .andRespond(withSuccess("""
                        [{"name":"jarvis","full_name":"octo/jarvis","fork":false,"private":false,"owner":{"login":"octo"},
                          "description":"Voice assistant","language":"Python","topics":["voice"],"html_url":"https://github.com/octo/jarvis"},
                         {"name":"empty","full_name":"octo/empty","fork":false,"owner":{"login":"octo"},"html_url":"https://github.com/octo/empty"},
                         {"name":"spring","full_name":"octo/spring","fork":true,"owner":{"login":"octo"}}]""",
                        MediaType.APPLICATION_JSON));
        server.expect(requestTo("https://api.test/repos/octo/jarvis/readme"))
                .andExpect(header("Accept", "application/vnd.github.raw+json"))
                .andRespond(withSuccess("# Jarvis\nStarts with a double clap and greets you with the weather.", MediaType.TEXT_PLAIN));
        server.expect(requestTo("https://api.test/repos/octo/empty/readme")).andRespond(withResourceNotFound());

        var result = importer.importUser(new Source(null, null, null, false, List.of(), "Über mich", "octo"));
        server.verify();

        assertThat(result.repos()).isEqualTo(2);
        assertThat(result.errors()).isEmpty();
        verify(store).delete("github_user == 'octo'");
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Document>> added = ArgumentCaptor.forClass(List.class);
        verify(store).add(added.capture());
        List<Document> docs = new ArrayList<>(added.getValue());
        assertThat(docs).extracting(d -> d.getMetadata().get("file")).containsExactly("GitHub-Profil octo", "jarvis", "empty");
        assertThat(docs).allSatisfy(d -> {
            assertThat(d.getMetadata()).containsEntry("collection", "Über mich").containsEntry("course", "GitHub");
        });
        assertThat(docs.get(1).getText()).contains("Voice assistant").contains("double clap").contains("Themen: voice");
        assertThat(docs.get(1).getMetadata()).containsEntry("url", "https://github.com/octo/jarvis");
        assertThat(docs.get(0).getText()).contains("Octo Cat").contains("Builds assistants");
    }

    @Test
    void githubSourceDefaultsToCourseGitHub() {
        assertThat(new Source(null, null, null, false, null, "Über mich", "octo").course()).isEqualTo("GitHub");
        assertThat(new Source(null, null, null, false, null, "Über mich", "octo").isGitHub()).isTrue();
    }
}
