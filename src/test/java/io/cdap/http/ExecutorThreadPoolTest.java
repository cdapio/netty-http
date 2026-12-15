/*
 * Copyright © 2021 Cask Data, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not
 * use this file except in compliance with the License. You may obtain a copy of
 * the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
 * WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the
 * License for the specific language governing permissions and limitations under
 * the License.
 */

package io.cdap.http;

import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelId;
import io.netty.channel.ChannelInboundHandler;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelPipeline;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.util.concurrent.EventExecutor;
import org.junit.Assert;
import org.junit.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Iterator;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import javax.annotation.Nullable;
import javax.ws.rs.POST;
import javax.ws.rs.Path;

/**
 * Unit test for testing the threading behavior when {@link NettyHttpService.Builder#setExecThreadPoolSize(int)} is
 * set to non-zero.
 */
public class ExecutorThreadPoolTest {

  @Test
  public void testSameEventThread() throws Exception {
    AtomicReference<Thread> handlerThread = new AtomicReference<>();

    NettyHttpService httpService = NettyHttpService.builder("test")
      .setExecThreadPoolSize(5)
      .setHttpHandlers(new TestHandler(handlerThread))
      .setChannelPipelineModifier(new ChannelPipelineModifier() {
        @Override
        public void modify(ChannelPipeline pipeline) {
          // Modify the pipeline to insert a handler before the dispatcher with the same EventExecutor
          // This is to test the invocation of the dispatcher would always be in the same thread
          // as the handler inserted before it.
          EventExecutor executor = pipeline.context("dispatcher").executor();
          pipeline.addBefore(executor, "dispatcher", "authenticator", new TestChannelHandler(handlerThread));
        }
      })
      .build();

    httpService.start();
    try {
      InetSocketAddress addr = httpService.getBindAddress();
      URL url = new URL(String.format("http://%s:%d/upload", addr.getHostName(), addr.getPort()));
      HttpURLConnection urlConn = (HttpURLConnection) url.openConnection();
      try {
        urlConn.setRequestMethod("POST");
        urlConn.setDoOutput(true);
        urlConn.setChunkedStreamingMode(32);

        // The NonStickyEventExecutorGroup has max run of 1024. So we create a data of size > 32K.
        String data = String.join("", Collections.nCopies(32768, "0123456789"));
        try (OutputStream os = urlConn.getOutputStream()) {
          os.write(data.getBytes(StandardCharsets.UTF_8));
        }

        Assert.assertEquals(HttpURLConnection.HTTP_OK, urlConn.getResponseCode());
      } finally {
        urlConn.disconnect();
      }
    } finally {
      httpService.stop();
    }
  }

  @Test
  public void testRouterOnExecExecutorInheritsExecutor() throws Exception {
    verifyRouterOnExecExecutor("router");
  }

  @Test
  public void testRenamedRouterOnExecExecutorInheritsExecutor() throws Exception {
    verifyRouterOnExecExecutor("custom-router");
  }

  @Test
  public void testRouterOnEventLoopKeepsDefaultExecutor() throws Exception {
    AtomicReference<EventExecutor> eventLoopRef = new AtomicReference<>();
    AtomicReference<EventExecutor> dispatcherExecutorRef = new AtomicReference<>();
    AtomicReference<EventExecutor> aggregatorExecutorRef = new AtomicReference<>();
    AtomicReference<EventExecutor> continueExecutorRef = new AtomicReference<>();

    NettyHttpService httpService = NettyHttpService.builder("test")
      .setExecThreadPoolSize(5)
      .setHttpHandlers(new TestHandler(null))
      .setChannelPipelineModifier(new ChannelPipelineModifier() {
        @Override
        public void modify(ChannelPipeline pipeline) {
          EventExecutor dispatcherExecutor = pipeline.context("dispatcher").executor();
          pipeline.addBefore(dispatcherExecutor, "dispatcher", "inspector", new ChannelInboundHandlerAdapter() {
            @Override
            public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
              eventLoopRef.set(ctx.channel().eventLoop());
              dispatcherExecutorRef.set(ctx.pipeline().context("dispatcher").executor());
              ChannelHandlerContext aggregatorCtx = ctx.pipeline().context("aggregator");
              if (aggregatorCtx != null) {
                aggregatorExecutorRef.set(aggregatorCtx.executor());
              }
              ChannelHandlerContext continueCtx = ctx.pipeline().context("continue");
              if (continueCtx != null) {
                continueExecutorRef.set(continueCtx.executor());
              }
              super.channelRead(ctx, msg);
            }
          });
        }
      })
      .build();

    httpService.start();
    try {
      InetSocketAddress addr = httpService.getBindAddress();
      sendPost(addr, "/aggregate", "payload", false, false);
      Assert.assertSame(eventLoopRef.get(), aggregatorExecutorRef.get());
      Assert.assertNotSame(dispatcherExecutorRef.get(), aggregatorExecutorRef.get());

      sendPost(addr, "/upload", "payload", false, true);
      Assert.assertSame(eventLoopRef.get(), continueExecutorRef.get());
      Assert.assertNotSame(dispatcherExecutorRef.get(), continueExecutorRef.get());
    } finally {
      httpService.stop();
    }
  }

  /**
   * Verifies that when {@code RequestRouter} is moved onto the dispatcher's {@link EventExecutor}
   * (under either its default name or a custom name), dynamically inserted {@code aggregator} and
   * {@code continue} handlers inherit the exact same {@link EventExecutor} and execute on the same
   * worker thread across aggregated, streaming, and keep-alive reconfigured requests.
   */
  private void verifyRouterOnExecExecutor(String routerName) throws Exception {
    AtomicReference<Thread> routerThread = new AtomicReference<>();
    AtomicReference<EventExecutor> eventLoopRef = new AtomicReference<>();
    AtomicReference<EventExecutor> dispatcherExecutorRef = new AtomicReference<>();
    AtomicReference<EventExecutor> routerExecutorRef = new AtomicReference<>();
    AtomicReference<EventExecutor> aggregatorExecutorRef = new AtomicReference<>();
    AtomicReference<EventExecutor> continueExecutorRef = new AtomicReference<>();
    AtomicReference<Throwable> assertionError = new AtomicReference<>();
    Set<ChannelId> seenChannels = Collections.newSetFromMap(new ConcurrentHashMap<>());

    NettyHttpService httpService = NettyHttpService.builder("test")
      .setExecThreadPoolSize(5)
      .setHttpHandlers(new TestHandler(routerThread))
      .setChannelPipelineModifier(new ChannelPipelineModifier() {
        @Override
        public void modify(ChannelPipeline pipeline) {
          EventExecutor dispatcherExecutor = pipeline.context("dispatcher").executor();
          ChannelInboundHandler routerHandler = (ChannelInboundHandler) pipeline.remove("router");
          pipeline.addBefore(dispatcherExecutor, "dispatcher", routerName,
                             new DelegatingRouterHandler(routerHandler, routerThread));
          pipeline.addBefore(dispatcherExecutor, "dispatcher", "inspector", new ChannelInboundHandlerAdapter() {
            @Override
            public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
              try {
                seenChannels.add(ctx.channel().id());
                eventLoopRef.set(ctx.channel().eventLoop());
                EventExecutor expectedExecutor = ctx.pipeline().context("dispatcher").executor();
                dispatcherExecutorRef.set(expectedExecutor);
                routerExecutorRef.set(ctx.pipeline().context(routerName).executor());
                Assert.assertFalse("Router and dynamic handlers should not run on the I/O event loop",
                                   ctx.channel().eventLoop().inEventLoop());
                Assert.assertSame("EventExecutor.next() should return itself",
                                  expectedExecutor, expectedExecutor.next());
                Iterator<EventExecutor> iterator = expectedExecutor.iterator();
                Assert.assertTrue(iterator.hasNext());
                Assert.assertSame(expectedExecutor, iterator.next());
                Assert.assertFalse(iterator.hasNext());
                Assert.assertSame("Router should keep the dispatcher's EventExecutor",
                                  expectedExecutor, routerExecutorRef.get());
                Assert.assertSame("Dynamic handler should execute synchronously on the router thread",
                                  routerThread.get(), Thread.currentThread());

                ChannelHandlerContext aggregatorCtx = ctx.pipeline().context("aggregator");
                aggregatorExecutorRef.set(aggregatorCtx == null ? null : aggregatorCtx.executor());
                ChannelHandlerContext continueCtx = ctx.pipeline().context("continue");
                continueExecutorRef.set(continueCtx == null ? null : continueCtx.executor());
              } catch (Throwable t) {
                assertionError.compareAndSet(null, t);
              }
              super.channelRead(ctx, msg);
            }
          });
        }
      })
      .build();

    httpService.start();
    try {
      InetSocketAddress addr = httpService.getBindAddress();
      // The NonStickyEventExecutorGroup has max run of 1024. Use > 32K in 32-byte chunks (> 1024 chunks).
      String largePayload = String.join("", Collections.nCopies(4096, "0123456789"));

      // 1. Non-streaming chunked request: attaches "aggregator" on the worker executor.
      String aggregatedLength = sendPost(addr, "/aggregate", largePayload, true, false);
      rethrowIfPresent(assertionError);
      Assert.assertEquals(Integer.toString(largePayload.getBytes(StandardCharsets.UTF_8).length), aggregatedLength);
      Assert.assertSame(dispatcherExecutorRef.get(), routerExecutorRef.get());
      Assert.assertSame(dispatcherExecutorRef.get(), aggregatorExecutorRef.get());
      Assert.assertNotSame(eventLoopRef.get(), aggregatorExecutorRef.get());
      Assert.assertNull(continueExecutorRef.get());

      // 2. Streaming request with Expect: 100-continue on the same keep-alive connection:
      // removes "aggregator" and attaches "continue" on the worker executor.
      sendPost(addr, "/upload", largePayload, true, true);
      rethrowIfPresent(assertionError);
      Assert.assertSame(dispatcherExecutorRef.get(), continueExecutorRef.get());
      Assert.assertNotSame(eventLoopRef.get(), continueExecutorRef.get());
      Assert.assertNull(aggregatorExecutorRef.get());

      // 3. Switch back to non-streaming on the keep-alive connection:
      // removes "continue" and re-attaches "aggregator" on the worker executor.
      String smallLength = sendPost(addr, "/aggregate", "small-body", false, false);
      rethrowIfPresent(assertionError);
      Assert.assertEquals(Integer.toString("small-body".getBytes(StandardCharsets.UTF_8).length), smallLength);
      Assert.assertSame(dispatcherExecutorRef.get(), aggregatorExecutorRef.get());
      Assert.assertNotSame(eventLoopRef.get(), aggregatorExecutorRef.get());
      Assert.assertNull(continueExecutorRef.get());
      Assert.assertEquals("Expected keep-alive channel reuse across requests", 1, seenChannels.size());
    } finally {
      httpService.stop();
    }
  }

  /**
   * Rethrows any assertion failure captured inside a Netty channel handler.
   */
  private void rethrowIfPresent(AtomicReference<Throwable> errorRef) throws Exception {
    Throwable error = errorRef.getAndSet(null);
    if (error instanceof Error) {
      throw (Error) error;
    }
    if (error instanceof Exception) {
      throw (Exception) error;
    }
    if (error != null) {
      throw new RuntimeException(error);
    }
  }

  /**
   * Sends an HTTP POST request and drains the response stream so keep-alive connections can be reused.
   */
  private String sendPost(InetSocketAddress addr, String path, String body,
                          boolean chunked, boolean expectContinue) throws IOException {
    URL url = URI.create(String.format("http://%s:%d%s", addr.getHostName(), addr.getPort(), path)).toURL();
    HttpURLConnection urlConn = (HttpURLConnection) url.openConnection();
    urlConn.setRequestMethod("POST");
    urlConn.setDoOutput(true);
    if (expectContinue) {
      urlConn.setRequestProperty("Expect", "100-continue");
    }
    if (chunked) {
      urlConn.setChunkedStreamingMode(32);
    }
    byte[] payload = body.getBytes(StandardCharsets.UTF_8);
    try (OutputStream os = urlConn.getOutputStream()) {
      os.write(payload);
    }
    Assert.assertEquals(HttpURLConnection.HTTP_OK, urlConn.getResponseCode());
    ByteArrayOutputStream responseBody = new ByteArrayOutputStream();
    try (InputStream is = urlConn.getInputStream()) {
      byte[] buf = new byte[1024];
      int len;
      while ((len = is.read(buf)) != -1) {
        responseBody.write(buf, 0, len);
      }
    }
    return new String(responseBody.toByteArray(), StandardCharsets.UTF_8);
  }

  /**
   * Delegates inbound events to {@code RequestRouter} while recording the executing thread.
   */
  private static final class DelegatingRouterHandler extends ChannelInboundHandlerAdapter {

    private final ChannelInboundHandler delegate;
    private final AtomicReference<Thread> routerThread;

    private DelegatingRouterHandler(ChannelInboundHandler delegate, AtomicReference<Thread> routerThread) {
      this.delegate = delegate;
      this.routerThread = routerThread;
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
      routerThread.set(Thread.currentThread());
      delegate.channelRead(ctx, msg);
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) throws Exception {
      delegate.exceptionCaught(ctx, cause);
    }
  }

  /**
   * A {@link ChannelHandler} for testing executor thread behavior.
   */
  private static final class TestChannelHandler extends ChannelInboundHandlerAdapter {

    private final AtomicReference<Thread> handlerThread;

    private TestChannelHandler(AtomicReference<Thread> handlerThread) {
      this.handlerThread = handlerThread;
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
      handlerThread.set(Thread.currentThread());
      super.channelRead(ctx, msg);
    }
  }

  /**
   * Test handler for testing executor thread behavior.
   */
  public static final class TestHandler extends AbstractHttpHandler {

    private static final Logger LOG = LoggerFactory.getLogger(TestHandler.class);

    @Nullable
    private final AtomicReference<Thread> handlerThread;

    public TestHandler(@Nullable AtomicReference<Thread> handlerThread) {
      this.handlerThread = handlerThread;
    }

    @POST
    @Path("/aggregate")
    public void aggregate(FullHttpRequest request, HttpResponder responder) {
      if (handlerThread != null && !Thread.currentThread().equals(handlerThread.get())) {
        responder.sendStatus(HttpResponseStatus.INTERNAL_SERVER_ERROR);
        return;
      }
      responder.sendString(HttpResponseStatus.OK, Integer.toString(request.content().readableBytes()));
    }

    @POST
    @Path("/upload")
    public BodyConsumer upload(HttpRequest request, HttpResponder responder) {
      if (handlerThread != null && !Thread.currentThread().equals(handlerThread.get())) {
        responder.sendStatus(HttpResponseStatus.INTERNAL_SERVER_ERROR);
        return null;
      }

      return new BodyConsumer() {
        @Override
        public void chunk(ByteBuf request, HttpResponder responder) {
          if (handlerThread != null && !Thread.currentThread().equals(handlerThread.get())) {
            responder.sendStatus(HttpResponseStatus.INTERNAL_SERVER_ERROR);
            throw new IllegalStateException("Wrong thread " + Thread.currentThread() + " " + handlerThread.get());
          }
        }

        @Override
        public void finished(HttpResponder responder) {
          if (handlerThread == null || Thread.currentThread().equals(handlerThread.get())) {
            responder.sendStatus(HttpResponseStatus.OK);
          } else {
            responder.sendStatus(HttpResponseStatus.INTERNAL_SERVER_ERROR);
          }
        }

        @Override
        public void handleError(Throwable cause) {
          LOG.error("Exception raised", cause);
        }
      };
    }
  }
}
