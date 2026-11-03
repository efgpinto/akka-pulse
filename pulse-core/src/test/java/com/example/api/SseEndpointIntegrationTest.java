package com.example.api;

import akka.javasdk.testkit.TestKit;
import akka.javasdk.testkit.TestKitSupport;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

public class SseEndpointIntegrationTest extends TestKitSupport {

  @Override
  protected TestKit.Settings testKitSettings() {
    return TestKit.Settings.DEFAULT.withDisabledComponents(Set.of(JwtEndpoint.class));
  }

  @Test
  public void tickerStreamsSequencedTicks() {
    var events = testKit.getSelfSseRouteTester()
        .receiveFirstN("/pulse/sse/ticker/1", 2, Duration.ofSeconds(10));

    assertThat(events).hasSize(2);
    assertThat(events.get(0).getData()).contains("\"seq\":0").contains("\"elapsedSeconds\"");
    assertThat(events.get(1).getData()).contains("\"seq\":1");
  }
}
