package com.opngw.sdk.dev;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.opngw.sdk.Env;
import com.opngw.sdk.Kind;
import com.opngw.sdk.OpngwException;
import com.opngw.sdk.StreamException;
import org.junit.jupiter.api.Test;

class StreamMediaDevTest {
  @Test
  void streamAndMediaAnswerUnsupportedInDev() throws Exception {
    try (DevRuntime r =
            DevRuntime.builder()
                .binding("STREAM", DevBinding.of(Kind.STREAM))
                .binding("MEDIA", DevBinding.of(Kind.MEDIA))
                .start();
        Env env = r.env()) {
      assertEquals(
          "{\"MEDIA\":{\"kind\":\"media\"},\"STREAM\":{\"kind\":\"stream\"}}", r.bindingsJson());
      StreamException s =
          assertThrows(StreamException.class, () -> env.stream("STREAM").videos().list());
      assertEquals(501, s.statusCode());
      assertEquals("InternalError", s.errorName());
      OpngwException m =
          assertThrows(
              OpngwException.class,
              () -> env.media("MEDIA").input(new byte[] {1, 2, 3}).output().bytes());
      assertEquals(501, m.status());
      assertEquals("unsupported_in_dev", m.code());
    }
  }
}
