package com.example.siteops.channel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withResourceNotFound;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.RestClient;

class WahaGatewayTest {

    private MockRestServiceServer waha;
    private WahaGateway gateway;

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder()
                .baseUrl("http://waha.test")
                .defaultHeader("X-Api-Key", "synthetic-api-key");
        waha = MockRestServiceServer.bindTo(builder).build();
        WahaProperties properties = new WahaProperties(true, "http://waha.test", "synthetic-api-key",
                "saha", "synthetic-webhook-key", UUID.randomUUID(), Duration.ZERO);
        gateway = new WahaGateway(builder.build(), properties);
    }

    @Test
    void sendsATextAsAReplyWithTheSessionAndTheKey() {
        waha.expect(requestTo("http://waha.test/api/sendText"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("X-Api-Key", "synthetic-api-key"))
                .andExpect(content().json("""
                        {"session":"saha","chatId":"111@lid","text":"Üzerinizde bekleyen iş yok.",
                         "reply_to":"false_111@lid_ABC"}
                        """, true))
                .andRespond(withSuccess("{\"id\":\"true_111@lid_OUT1\"}", MediaType.APPLICATION_JSON));

        assertThat(gateway.sendText("111@lid", "Üzerinizde bekleyen iş yok.", "false_111@lid_ABC"))
                .contains("true_111@lid_OUT1");
        waha.verify();
    }

    @Test
    void leavesOutReplyToWhenThereIsNothingToAnswer() {
        waha.expect(requestTo("http://waha.test/api/sendText"))
                .andExpect(content().json("{\"session\":\"saha\",\"chatId\":\"111@lid\",\"text\":\"Günaydın\"}", true))
                .andRespond(withSuccess("{\"id\":{\"_serialized\":\"true_111@lid_OUT2\"}}", MediaType.APPLICATION_JSON));

        assertThat(gateway.sendText("111@lid", "Günaydın", null)).contains("true_111@lid_OUT2");
    }

    @Test
    void aSendWithoutAnIdInTheAnswerStillCountsAsSent() {
        waha.expect(requestTo("http://waha.test/api/sendText"))
                .andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));

        assertThat(gateway.sendText("111@lid", "Günaydın", null)).isEmpty();
    }

    @Test
    void aFailedSendIsAnErrorNotASilentSuccess() {
        waha.expect(requestTo("http://waha.test/api/sendText")).andRespond(withServerError());

        assertThatThrownBy(() -> gateway.sendText("111@lid", "Günaydın", null))
                .isInstanceOf(HttpServerErrorException.class);
    }

    @Test
    void looksUpThePhoneBehindAHiddenAddress() {
        waha.expect(requestTo("http://waha.test/api/saha/lids/111%40lid"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("{\"lid\":\"111@lid\",\"pn\":\"905321234567@c.us\"}",
                        MediaType.APPLICATION_JSON));

        assertThat(gateway.phoneOf("111@lid")).contains("905321234567");
        waha.verify();
    }

    @Test
    void anAddressTheProviderSaysItCannotMapHasNoPhone() {
        waha.expect(requestTo("http://waha.test/api/saha/lids/222%40lid"))
                .andRespond(withSuccess("{\"lid\":\"222@lid\",\"pn\":null}", MediaType.APPLICATION_JSON));

        assertThat(gateway.phoneOf("222@lid")).isEmpty();
    }

    @Test
    void aNotFoundAnswerIsAnErrorBecauseItMayBeAMissingSession() {
        waha.expect(requestTo("http://waha.test/api/saha/lids/333%40lid"))
                .andRespond(withResourceNotFound());

        assertThatThrownBy(() -> gateway.phoneOf("333@lid"))
                .isInstanceOf(HttpClientErrorException.NotFound.class);
    }

    @Test
    void anAnswerWithoutTheExpectedFieldIsAnErrorNotAStranger() {
        waha.expect(requestTo("http://waha.test/api/saha/lids/555%40lid"))
                .andRespond(withSuccess("{\"message\":\"something else\"}", MediaType.APPLICATION_JSON));

        assertThatThrownBy(() -> gateway.phoneOf("555@lid")).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void aDirectAddressAlreadyCarriesThePhoneAndNeedsNoCall() {
        assertThat(gateway.phoneOf("905321234567@c.us")).contains("905321234567");
        assertThat(gateway.phoneOf("not-a-number@c.us")).isEmpty();
        waha.verify();
    }

    @Test
    void aProviderOutageDuringLookupIsAnErrorNotAStranger() {
        waha.expect(requestTo("http://waha.test/api/saha/lids/444%40lid")).andRespond(withServerError());

        assertThatThrownBy(() -> gateway.phoneOf("444@lid")).isInstanceOf(HttpServerErrorException.class);
    }
}
