package unirag;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import unirag.chat.ChatService;
import unirag.chat.ChatStore;
import unirag.rag.RagService.Answer;
import unirag.rag.RagService.SourceRef;
import unirag.web.ChatController;

/** HTTP shape of the chat API, especially the event stream. */
class ChatControllerTest {

    ChatStore store = mock(ChatStore.class);
    ChatService chats = mock(ChatService.class);
    UniRagProperties props = new UniRagProperties("", new UniRagProperties.Retrieval(6, 0.45), "/tmp", List.of());
    MockMvc mvc = MockMvcBuilders.standaloneSetup(new ChatController(store, chats, props)).build();

    @Test
    void sendStreamsSourcesTokensAndDone() throws Exception {
        SourceRef ref = new SourceRef(1, "ML", "A.pdf", "x/A.pdf", "Seite", 3, 3, 0.8, true, "Bagging");
        when(chats.send(eq(1L), eq("Was ist Bagging?"), any(), any())).thenAnswer(inv -> {
            ChatService.Listener l = inv.getArgument(3);
            l.started(41);
            l.sources(List.of(ref));
            l.token("Stichproben ");
            l.token("[1].");
            l.done(42, new Answer("Stichproben [1].", true, List.of(ref)), false);
            return (ChatService.Turn) () -> { };
        });

        var started = mvc.perform(post("/api/chats/1/send").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"  Was ist Bagging?  \"}"))
                .andExpect(request().asyncStarted())
                .andReturn();
        mvc.perform(asyncDispatch(started))
                .andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.allOf(
                        org.hamcrest.Matchers.containsString("event:started\ndata: {\"questionId\":41}"),
                        org.hamcrest.Matchers.containsString("event:sources"),
                        org.hamcrest.Matchers.containsString("event:token\ndata: {\"text\":\"Stichproben \"}"),
                        org.hamcrest.Matchers.containsString("event:done"),
                        org.hamcrest.Matchers.containsString("\"messageId\":42"))));
    }

    @Test
    void emptyQuestionIsRejected() throws Exception {
        mvc.perform(post("/api/chats/1/send").contentType(MediaType.APPLICATION_JSON).content("{\"question\":\" \"}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void unknownChatIs404() throws Exception {
        when(store.find(anyLong())).thenReturn(Optional.empty());
        mvc.perform(get("/api/chats/9")).andExpect(status().isNotFound());
    }

    @Test
    void unknownCourseIsRejected() throws Exception {
        mvc.perform(post("/api/chats").contentType(MediaType.APPLICATION_JSON).content("{\"course\":\"Hacking\"}"))
                .andExpect(status().isBadRequest());
    }
}
