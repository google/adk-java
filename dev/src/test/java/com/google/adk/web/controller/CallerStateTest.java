/*
 * Copyright 2026 Google LLC
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.google.adk.web.controller;

import static com.google.common.truth.Truth.assertThat;
import static java.nio.charset.StandardCharsets.UTF_8;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

final class CallerStateTest {

  @Test
  void sameJson_nestedValuesWithNumbersWrittenDifferently_match() {
    Object stored = ImmutableMap.of("limits", ImmutableList.of(5.0, ImmutableMap.of("max", 10L)));
    Object sent = ImmutableMap.of("limits", ImmutableList.of(5, ImmutableMap.of("max", 10.0)));

    assertThat(CallerState.sameJson(stored, sent)).isTrue();
  }

  @Test
  void sameJson_valuesTheServerWritesAsText_matchWhatTheClientSendsBack() {
    // A read writes a float as its shortest decimal and bytes as base64.
    assertThat(CallerState.sameJson(0.1f, 0.1)).isTrue();
    assertThat(CallerState.sameJson("hi".getBytes(UTF_8), "aGk=")).isTrue();
    assertThat(CallerState.sameJson(Double.NaN, "NaN")).isTrue();
  }

  @Test
  void sameJson_largeLongEchoedRoundedByTheBrowser_match() {
    // A browser's JSON.parse rounds 9007199254740993 to 9007199254740992, so its echo differs.
    assertThat(CallerState.sameJson(9007199254740993L, 9007199254740992L)).isTrue();
  }

  @Test
  void sameJson_differentValues_doNotMatch() {
    assertThat(CallerState.sameJson(ImmutableList.of(1, 2), ImmutableList.of(1, 2, 3))).isFalse();
    assertThat(CallerState.sameJson(ImmutableMap.of("a", 1), ImmutableMap.of("b", 1))).isFalse();
    assertThat(CallerState.sameJson(5L, "5")).isFalse();
    assertThat(CallerState.sameJson("x", null)).isFalse();
    assertThat(CallerState.sameJson(Double.NaN, 0)).isFalse();
    assertThat(CallerState.sameJson(5L, 6L)).isFalse();
  }

  @Test
  void sameJson_valueWithNoJsonForm_neverMatches() {
    Object unserializable = new Object();

    assertThat(CallerState.sameJson(unserializable, Map.of())).isFalse();
  }

  @Test
  void withoutEchoedSharedKeys_keepsSessionKeysAndChangedSharedKeys() {
    Map<String, Object> stored = ImmutableMap.of("app:a", "1", "user:b", "2", "own", "3");
    Map<String, Object> delta =
        ImmutableMap.of("app:a", "1", "user:b", "changed", "own", "3", "temp:t", "4");

    assertThat(CallerState.withoutEchoedSharedKeys(delta, stored))
        .containsExactly("user:b", "changed", "own", "3", "temp:t", "4");
  }

  @Test
  void withoutEchoedSharedKeys_dropsAnEchoedRemovalOfAnAbsentSharedKey() {
    // The dev UI echoes a removed key as the sentinel; it is already gone, so it is a no-op.
    Map<String, Object> delta = ImmutableMap.of("app:gone", "__ADK_SENTINEL_REMOVED__");

    assertThat(CallerState.withoutEchoedSharedKeys(delta, ImmutableMap.of())).isEmpty();
  }

  @Test
  void withoutEchoedSharedKeys_keepsARemovalOfAnExistingSharedKey() {
    Map<String, Object> stored = ImmutableMap.of("app:a", "1");
    Map<String, Object> delta = ImmutableMap.of("app:a", "__ADK_SENTINEL_REMOVED__");

    assertThat(CallerState.withoutEchoedSharedKeys(delta, stored)).containsKey("app:a");
  }
}
