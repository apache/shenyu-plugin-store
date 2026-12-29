/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.apache.shenyu.e2e.testcase.tars;

import com.fasterxml.jackson.databind.JsonNode;
import org.apache.shenyu.common.dto.ConditionData;
import org.apache.shenyu.common.dto.MetaData;
import org.apache.shenyu.common.dto.PluginData;
import org.apache.shenyu.common.dto.RuleData;
import org.apache.shenyu.common.dto.SelectorData;
import org.apache.shenyu.common.enums.MatchModeEnum;
import org.apache.shenyu.common.enums.OperatorEnum;
import org.apache.shenyu.common.enums.ParamTypeEnum;
import org.apache.shenyu.common.enums.SelectorTypeEnum;
import org.apache.shenyu.plugin.api.result.ShenyuResultEnum;
import org.apache.shenyu.sync.data.api.MetaDataSubscriber;
import org.apache.shenyu.sync.data.api.PluginDataSubscriber;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.reactive.context.ReactiveWebServerApplicationContext;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.WebTestClient;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Exercises the store starter through the HTTP gateway and a TCP TARS provider.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TarsGatewayTest {

    private static final String PATH = "/tars/echo";

    private final RuleData rule = RuleData.builder()
            .id("tars-rule").selectorId("tars-selector").pluginName("tars").name(PATH)
            .enabled(true).loged(false).sort(1).matchRestful(false)
            .matchMode(MatchModeEnum.AND.getCode()).conditionDataList(List.of(uri(PATH))).build();

    private TarsProvider provider;

    private ReactiveWebServerApplicationContext gateway;

    private WebTestClient client;

    @BeforeAll
    void start() throws IOException {
        provider = new TarsProvider();
        final int port = provider.start();
        gateway = (ReactiveWebServerApplicationContext) new SpringApplicationBuilder(Gateway.class)
                .run("--server.address=127.0.0.1", "--server.port=0", "--spring.main.allow-bean-definition-overriding=true");
        client = WebTestClient.bindToServer().baseUrl("http://127.0.0.1:" + gateway.getWebServer().getPort())
                .responseTimeout(Duration.ofSeconds(10)).build();
        PluginDataSubscriber plugins = gateway.getBean(PluginDataSubscriber.class);
        plugins.onSubscribe(PluginData.builder().id("tars").name("tars").enabled(true).config("{}").build());
        plugins.onSelectorSubscribe(SelectorData.builder()
                .id("tars-selector").pluginName("tars").name("/tars")
                .enabled(true).logged(false).continued(true).sort(1).matchRestful(false)
                .type(SelectorTypeEnum.CUSTOM_FLOW.getCode()).matchMode(MatchModeEnum.AND.getCode())
                .conditionList(List.of(uri("/tars/**")))
                .handle("[{\"upstreamUrl\":\"127.0.0.1:" + port + "\"}]").build());
        plugins.onRuleSubscribe(rule);
    }

    @BeforeEach
    void registerService() {
        publishMetadata(TarsProvider.FIRST);
    }

    @AfterAll
    void stop() throws IOException {
        try {
            if (Objects.nonNull(gateway)) {
                gateway.close();
            }
        } finally {
            if (Objects.nonNull(provider)) {
                provider.close();
            }
        }
    }

    @Test
    void routesToUpdatedServantWithoutRestarting() {
        invoke("hello").expectStatus().isOk().expectBody(String.class).isEqualTo(TarsProvider.FIRST + "/hello");
        publishMetadata(TarsProvider.SECOND);
        invoke("hello").expectStatus().isOk().expectBody(String.class).isEqualTo(TarsProvider.SECOND + "/hello");
    }

    @Test
    void stopsRoutingWhenTheRuleIsRemoved() {
        PluginDataSubscriber plugins = gateway.getBean(PluginDataSubscriber.class);
        plugins.unRuleSubscribe(rule);
        try {
            invoke("blocked").expectBody(JsonNode.class)
                    .value(body -> assertThat(body.path("code").asInt()).isEqualTo(ShenyuResultEnum.RULE_NOT_FOUND.getCode()));
            assertThat(provider.lastRequest()).isNotEqualTo("blocked");
        } finally {
            plugins.onRuleSubscribe(rule);
        }
        invoke("restored").expectStatus().isOk().expectBody(String.class).isEqualTo(TarsProvider.FIRST + "/restored");
    }

    @Test
    void acceptsAnEmptyStringResult() {
        invoke("empty").expectStatus().isOk().expectBody().isEmpty();
        assertThat(provider.lastRequest()).isEqualTo("empty");
    }

    @ParameterizedTest
    @ValueSource(strings = {"fail", "missing"})
    void reportsProviderErrors(final String value) {
        // TARS 1.7.2 also fails decoding when the provider omits the required String result.
        invoke(value).expectStatus().isEqualTo(500).expectBody(JsonNode.class)
                .value(body -> {
                    assertThat(body.path("code").asInt()).isEqualTo(500);
                    assertThat(body.path("message").asText()).isEqualTo("Internal Server Error");
                });
        assertThat(provider.lastRequest()).isEqualTo(value);
    }

    private WebTestClient.ResponseSpec invoke(final String value) {
        return client.post().uri(PATH).contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of("value", value)).exchange();
    }

    private void publishMetadata(final String serviceName) {
        MetaData metadata = MetaData.builder()
                .id("tars-echo").appName("Shenyu").contextPath("/tars").path(PATH).rpcType("tars")
                .serviceName(serviceName).methodName("echo").parameterTypes("java.lang.String").enabled(true)
                .rpcExt("""
                        {"methodInfo":[{"methodName":"echo","returnType":"java.lang.String",
                          "params":[{"left":"java.lang.String","right":"value"}]}]}
                        """).build();
        gateway.getBeansOfType(MetaDataSubscriber.class).values().forEach(subscriber -> subscriber.onSubscribe(metadata));
    }

    private static ConditionData uri(final String pattern) {
        ConditionData condition = new ConditionData();
        condition.setParamType(ParamTypeEnum.URI.getName());
        condition.setOperator(OperatorEnum.MATCH.getAlias());
        condition.setParamName("/");
        condition.setParamValue(pattern);
        return condition;
    }

    @EnableAutoConfiguration
    static class Gateway {
    }
}
