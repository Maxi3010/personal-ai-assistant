package unirag.chat;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

/**
 * Everything under "unirag.chat:" in application.yml.
 * {@code historyChars}: how much of the earlier conversation (newest first) goes into the prompt.
 * About 4 characters per token; with num-ctx 8192 and six source pages, 6000 leaves room for the answer.
 */
@ConfigurationProperties("unirag.chat")
public record ChatProperties(Integer historyChars) {

    @ConstructorBinding
    public ChatProperties {
        historyChars = historyChars == null ? 6000 : historyChars;
    }
}
