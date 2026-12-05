package com.opngw.sdk;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

class SdkTest {
  @Test
  void versionMatchesTheTypeScriptPackage() throws IOException {
    String json = Files.readString(Path.of("../../js/sdk/package.json"));
    var m = Pattern.compile("\"version\"\\s*:\\s*\"([^\"]+)\"").matcher(json);
    org.junit.jupiter.api.Assertions.assertTrue(m.find());
    assertEquals(m.group(1), Sdk.VERSION);
  }
}
