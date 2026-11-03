package com.example.api;

import akka.NotUsed;
import akka.http.javadsl.model.HttpResponse;
import akka.javasdk.annotations.Acl;
import akka.javasdk.annotations.http.Get;
import akka.javasdk.annotations.http.HttpEndpoint;
import akka.javasdk.http.HttpResponses;
import akka.stream.javadsl.Source;

import java.time.Duration;

/**
 * Server-sent event probe for measuring how long the platform ingress keeps a stream open. A route
 * rule without allowStreaming is expected to end the stream at its response timeout; a rule with
 * allowStreaming raises that limit.
 */
@HttpEndpoint("/pulse/sse")
@Acl(allow = @Acl.Matcher(principal = Acl.Principal.INTERNET))
public class SseEndpoint {

  /** One server-push event from the ticker stream. */
  public record Tick(long seq, long elapsedSeconds, long serverTimeMillis) {}

  private static final int MIN_INTERVAL_SECONDS = 1;
  private static final int MAX_INTERVAL_SECONDS = 60;

  /**
   * Streams one {@link Tick} every {intervalSeconds} (clamped to 1..60) until the client or the
   * infrastructure closes the stream.
   */
  @Get("/ticker/{intervalSeconds}")
  public HttpResponse ticker(int intervalSeconds) {
    var seconds = Math.max(MIN_INTERVAL_SECONDS, Math.min(MAX_INTERVAL_SECONDS, intervalSeconds));
    var startMillis = System.currentTimeMillis();
    var ticks = Source.tick(Duration.ZERO, Duration.ofSeconds(seconds), NotUsed.getInstance())
        .zipWithIndex()
        .map(pair -> {
          var now = System.currentTimeMillis();
          return new Tick(pair.second(), (now - startMillis) / 1000, now);
        });
    return HttpResponses.serverSentEvents(ticks);
  }
}
