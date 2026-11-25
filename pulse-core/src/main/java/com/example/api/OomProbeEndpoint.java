package com.example.api;

import akka.http.javadsl.model.HttpResponse;
import akka.javasdk.annotations.Acl;
import akka.javasdk.annotations.http.HttpEndpoint;
import akka.javasdk.annotations.http.Post;
import akka.javasdk.http.HttpResponses;
import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Fills the JVM heap until it throws {@code java.lang.OutOfMemoryError: Java heap space}. Used to
 * check how an OOM is visible to a customer (logs, metrics, service status). With
 * {@code -XX:+ExitOnOutOfMemoryError} the JVM prints "Terminating due to
 * java.lang.OutOfMemoryError: Java heap space" and exits, and the instance restarts.
 *
 * <p>Destructive: it takes down the instance that serves the request. The allocation starts on a
 * separate thread after a short delay, so the caller gets the 202 response first.
 */
@HttpEndpoint("/pulse/probes")
@Acl(allow = @Acl.Matcher(principal = Acl.Principal.INTERNET))
public class OomProbeEndpoint {

  private static final Logger logger = LoggerFactory.getLogger(OomProbeEndpoint.class);
  private static final int CHUNK_BYTES = 16 * 1024 * 1024;
  private static final long START_DELAY_MILLIS = 1000;

  public record OomTriggered(String probe, String instanceId, long maxHeapBytes,
                             List<String> jvmArguments, String note) {}

  @Post("/oom")
  public HttpResponse oom() {
    var runtime = Runtime.getRuntime();
    var jvmArgs = ManagementFactory.getRuntimeMXBean().getInputArguments();
    var instanceId = System.getenv().getOrDefault("HOSTNAME", "local");
    logger.warn("OOM probe triggered on instance [{}]: filling heap (max {} bytes) in {} ms",
        instanceId, runtime.maxMemory(), START_DELAY_MILLIS);

    var thread = new Thread(OomProbeEndpoint::fillHeap, "pulse-oom-probe");
    thread.setDaemon(true);
    thread.start();

    return HttpResponses.accepted(new OomTriggered("oom", instanceId, runtime.maxMemory(), jvmArgs,
        "Heap allocation starts in " + START_DELAY_MILLIS + " ms"));
  }

  private static void fillHeap() {
    try {
      TimeUnit.MILLISECONDS.sleep(START_DELAY_MILLIS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return;
    }
    // Local list: if the JVM survives the OOM, the chunks become garbage when this thread ends.
    var chunks = new ArrayList<byte[]>();
    while (true) {
      chunks.add(new byte[CHUNK_BYTES]);
    }
  }
}
