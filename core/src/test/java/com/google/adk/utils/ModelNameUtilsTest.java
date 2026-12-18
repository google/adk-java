/*
 * Copyright 2025 Google LLC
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

package com.google.adk.utils;

import static com.google.common.truth.Truth.assertThat;

import com.google.adk.models.Gemini;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public class ModelNameUtilsTest {

  @Test
  public void isGemini2Model_withGemini2Model_returnsTrue() {
    assertThat(ModelNameUtils.isGemini2Model("gemini-2.5-flash")).isTrue();
  }

  @Test
  public void isGemini2Model_withNonGemini2Model_returnsFalse() {
    assertThat(ModelNameUtils.isGemini2Model("gemini-1.5-pro")).isFalse();
  }

  @Test
  public void isGemini2Model_withPathBasedGemini2Model_returnsTrue() {
    assertThat(
            ModelNameUtils.isGemini2Model(
                "projects/test-project/locations/us-central1/publishers/google/models/gemini-2.5-flash"))
        .isTrue();
  }

  @Test
  public void isGemini2Model_withPathBasedNonGemini2Model_returnsFalse() {
    assertThat(
            ModelNameUtils.isGemini2Model(
                "projects/test-project/locations/us-central1/publishers/google/models/gemini-1.5-pro"))
        .isFalse();
  }

  @Test
  public void isGemini2Model_withApigeeGemini2Model_returnsTrue() {
    assertThat(ModelNameUtils.isGemini2Model("apigee/gemini-2.5-flash")).isTrue();
  }

  @Test
  public void isGemini2Model_withApigeeV1Gemini2Model_returnsTrue() {
    assertThat(ModelNameUtils.isGemini2Model("apigee/v1/gemini-2.5-flash")).isTrue();
  }

  @Test
  public void isGemini2Model_withApigeeProviderGemini2Model_returnsTrue() {
    assertThat(ModelNameUtils.isGemini2Model("apigee/gemini/gemini-2.5-flash")).isTrue();
  }

  @Test
  public void isGemini2Model_withApigeeProviderVertexGemini2Model_returnsTrue() {
    assertThat(ModelNameUtils.isGemini2Model("apigee/vertex_ai/gemini-2.5-flash")).isTrue();
  }

  @Test
  public void isGemini2Model_withApigeeProviderV1Gemini2Model_returnsTrue() {
    assertThat(ModelNameUtils.isGemini2Model("apigee/gemini/v1/gemini-2.5-flash")).isTrue();
  }

  @Test
  public void isGemini2Model_withApigeeProviderV1BetaGemini2Model_returnsTrue() {
    assertThat(ModelNameUtils.isGemini2Model("apigee/vertex_ai/v1beta/gemini-2.5-flash")).isTrue();
  }

  @Test
  public void isGemini2Model_withNullModel_returnsFalse() {
    assertThat(ModelNameUtils.isGemini2Model(null)).isFalse();
  }

  @Test
  public void isGemini2OrAbove_withGemini3Model_returnsTrue() {
    assertThat(ModelNameUtils.isGemini2OrAbove("gemini-3.0-pro")).isTrue();
  }

  @Test
  public void isGemini2OrAbove_withGemini2Model_returnsTrue() {
    assertThat(ModelNameUtils.isGemini2OrAbove("gemini-2.0-pro")).isTrue();
  }

  @Test
  public void isGemini2OrAbove_withGemini25Model_returnsTrue() {
    assertThat(ModelNameUtils.isGemini2OrAbove("gemini-2.5-flash")).isTrue();
  }

  @Test
  public void isGemini2OrAbove_withGemini1Model_returnsFalse() {
    assertThat(ModelNameUtils.isGemini2OrAbove("gemini-1.5-pro")).isFalse();
  }

  @Test
  public void isGemini2OrAbove_withInvalid_returnsFalse() {
    assertThat(ModelNameUtils.isGemini2OrAbove("???")).isFalse();
  }

  @Test
  public void isGemini2OrAbove_withInvalidGemini1Version_returnsFalse() {
    assertThat(ModelNameUtils.isGemini2OrAbove("gemini-01")).isFalse();
  }

  @Test
  public void isGemini2OrAbove_withPathBasedGemini3Model_returnsTrue() {
    assertThat(
            ModelNameUtils.isGemini2OrAbove(
                "projects/test-project/locations/us-central1/publishers/google/models/gemini-3.0-flash"))
        .isTrue();
  }

  @Test
  public void isGemini2OrAbove_withPathBasedGemini1Model_returnsFalse() {
    assertThat(
            ModelNameUtils.isGemini2OrAbove(
                "projects/test-project/locations/us-central1/publishers/google/models/gemini-1.5-pro"))
        .isFalse();
  }

  @Test
  public void isGemini2OrAbove_withApigeeGemini3Model_returnsTrue() {
    assertThat(ModelNameUtils.isGemini2OrAbove("apigee/gemini-3.0-flash")).isTrue();
  }

  @Test
  public void isGemini2OrAbove_withApigeeProviderV1BetaGemini3Model_returnsTrue() {
    assertThat(ModelNameUtils.isGemini2OrAbove("apigee/vertex_ai/v1beta/gemini-3.0-flash"))
        .isTrue();
  }

  @Test
  public void isGemini2OrAbove_withUnnumberedCurrentModels_returnsTrue() {
    assertThat(ModelNameUtils.isGemini2OrAbove("gemini-flash-latest")).isTrue();
    assertThat(ModelNameUtils.isGemini2OrAbove("models/gemini-flash-latest")).isTrue();
    assertThat(ModelNameUtils.isGemini2OrAbove("gemini/gemini-flash-latest")).isTrue();
    assertThat(ModelNameUtils.isGemini2OrAbove("gemini-early-exp")).isTrue();
  }

  @Test
  public void isGemini2OrAbove_withLegacyOrMalformedModels_returnsFalse() {
    assertThat(ModelNameUtils.isGemini2OrAbove("gemini-pro")).isFalse();
    assertThat(ModelNameUtils.isGemini2OrAbove("gemini-ultra")).isFalse();
    assertThat(ModelNameUtils.isGemini2OrAbove("gemini-exp-1206")).isFalse();
    assertThat(ModelNameUtils.isGemini2OrAbove("gemini-live-2.5-flash-native-audio")).isFalse();
    assertThat(ModelNameUtils.isGemini2OrAbove("gemini-live-2.0-flash")).isFalse();
    assertThat(ModelNameUtils.isGemini2OrAbove("gemini-live-2.5")).isFalse();
    assertThat(ModelNameUtils.isGemini2OrAbove("gemini-live-2.")).isFalse();
    assertThat(ModelNameUtils.isGemini2OrAbove("gemini-live-2-")).isFalse();
    assertThat(ModelNameUtils.isGemini2OrAbove("gemini-live-v2-flash")).isFalse();
    assertThat(ModelNameUtils.isGemini2OrAbove("gemini-live-v2.-flash")).isFalse();
    assertThat(ModelNameUtils.isGemini2OrAbove("gemini-live-")).isFalse();
    assertThat(ModelNameUtils.isGemini2OrAbove("gemini-robotics-er-1.5-preview")).isFalse();
    assertThat(ModelNameUtils.isGemini2OrAbove("gemini-robotics-er-1.5-")).isFalse();
    assertThat(ModelNameUtils.isGemini2OrAbove("gemini-3.")).isFalse();
    assertThat(ModelNameUtils.isGemini2OrAbove("gemini-v2.")).isFalse();
    assertThat(ModelNameUtils.isGemini2OrAbove("gemini-v99999999999")).isFalse();
    assertThat(ModelNameUtils.isGemini2OrAbove("gemini-")).isFalse();
  }

  @Test
  public void isGemini2OrAbove_withNullModel_returnsFalse() {
    assertThat(ModelNameUtils.isGemini2OrAbove(null)).isFalse();
  }

  @Test
  public void isGemini3OrAbove_withGemini3AndLaterModels_returnsTrue() {
    assertThat(ModelNameUtils.isGemini3OrAbove("gemini-3.8-flash")).isTrue();
    assertThat(ModelNameUtils.isGemini3OrAbove("gemini-3.99999999999-flash")).isTrue();
    assertThat(ModelNameUtils.isGemini3OrAbove("gemini-4-hydrogen")).isTrue();
    assertThat(ModelNameUtils.isGemini3OrAbove("gemini-v4-live")).isTrue();
    assertThat(
            ModelNameUtils.isGemini3OrAbove(
                "projects/p/locations/global/publishers/google/models/gemini-3.0-pro"))
        .isTrue();
    assertThat(ModelNameUtils.isGemini3OrAbove("gemini-flash-latest")).isTrue();
    assertThat(ModelNameUtils.isGemini3OrAbove("gemini-pro-latest")).isTrue();
    assertThat(ModelNameUtils.isGemini3OrAbove("gemini-flash-early-exp")).isTrue();
    assertThat(ModelNameUtils.isGemini3OrAbove("models/gemini-flash-latest")).isTrue();
    assertThat(ModelNameUtils.isGemini3OrAbove("gemini/gemini-flash-latest")).isTrue();
    assertThat(
            ModelNameUtils.isGemini3OrAbove(
                "projects/p/locations/global/publishers/google/models/gemini-flash-latest"))
        .isTrue();
  }

  @Test
  public void isGemini3OrAbove_withPre3MalformedOrNonGeminiModels_returnsFalse() {
    assertThat(ModelNameUtils.isGemini3OrAbove("gemini-2.5-computer-use-preview-10-2025"))
        .isFalse();
    assertThat(ModelNameUtils.isGemini3OrAbove("gemini-pro")).isFalse();
    assertThat(ModelNameUtils.isGemini3OrAbove("gemini-pro-vision")).isFalse();
    assertThat(ModelNameUtils.isGemini3OrAbove("gemini-ultra")).isFalse();
    assertThat(ModelNameUtils.isGemini3OrAbove("gemini-exp-1206")).isFalse();
    assertThat(ModelNameUtils.isGemini3OrAbove("gemini-live-2.5-flash-native-audio")).isFalse();
    assertThat(ModelNameUtils.isGemini3OrAbove("gemini-live-2.0-flash")).isFalse();
    assertThat(ModelNameUtils.isGemini3OrAbove("gemini-live-2.5")).isFalse();
    assertThat(ModelNameUtils.isGemini3OrAbove("gemini-live-2.")).isFalse();
    assertThat(ModelNameUtils.isGemini3OrAbove("gemini-live-2-")).isFalse();
    assertThat(ModelNameUtils.isGemini3OrAbove("gemini-live-v2-flash")).isFalse();
    assertThat(ModelNameUtils.isGemini3OrAbove("gemini-live-")).isFalse();
    assertThat(ModelNameUtils.isGemini3OrAbove("gemini-robotics-er-1.5-preview")).isFalse();
    assertThat(ModelNameUtils.isGemini3OrAbove("gemini-robotics-er-1.5-")).isFalse();
    assertThat(ModelNameUtils.isGemini3OrAbove("models/nested/gemini-3.8-live")).isFalse();
    assertThat(ModelNameUtils.isGemini3OrAbove("models/gemini-3.8-flash/foo-live")).isFalse();
    assertThat(ModelNameUtils.isGemini3OrAbove("gemini-3.8-flash/foo-live")).isFalse();
    assertThat(ModelNameUtils.isGemini3OrAbove("gemini-pro/foo")).isFalse();
    assertThat(ModelNameUtils.isGemini3OrAbove("apigee/a/b/c/gemini-3.8-live")).isFalse();
    assertThat(ModelNameUtils.isGemini3OrAbove("projects/x/models/gemini-3.8-live")).isFalse();
    assertThat(ModelNameUtils.isGemini3OrAbove("gemini-3.")).isFalse();
    assertThat(ModelNameUtils.isGemini3OrAbove("gemini-v2.")).isFalse();
    assertThat(ModelNameUtils.isGemini3OrAbove("gemini-v99999999999")).isFalse();
    assertThat(ModelNameUtils.isGemini3OrAbove("gemini-")).isFalse();
    assertThat(ModelNameUtils.isGemini3OrAbove("claude-sonnet-4-5")).isFalse();
    assertThat(ModelNameUtils.isGemini3OrAbove("")).isFalse();
    assertThat(ModelNameUtils.isGemini3OrAbove(null)).isFalse();
  }

  @Test
  public void isGeminiModel_withModelsAndProviderPrefixes_extractsModelName() {
    assertThat(ModelNameUtils.isGeminiModel("models/gemini-flash-latest")).isTrue();
    assertThat(ModelNameUtils.isGeminiModel("gemini/gemini-flash-latest")).isTrue();
    assertThat(ModelNameUtils.isGeminiModel("openrouter/google/gemini-3.8-flash")).isTrue();
    assertThat(ModelNameUtils.isGeminiModel("models/nested/gemini-3.8-live")).isFalse();
    assertThat(ModelNameUtils.isGeminiModel("models/gemini-3.8-flash/foo-live")).isFalse();
    assertThat(ModelNameUtils.isGeminiModel("gemini-proxy/claude-sonnet-4")).isFalse();
    assertThat(ModelNameUtils.isGeminiModel("apigee/a/b/c/gemini-3.8-live")).isFalse();
    assertThat(ModelNameUtils.isGeminiModel("projects/x/models/gemini-3.8-live")).isFalse();
    assertThat(ModelNameUtils.isGemini2Model("models/gemini-2.5-flash")).isTrue();
  }

  @Test
  public void isGeminiModel_withGeminiModel_returnsTrue() {
    assertThat(ModelNameUtils.isGeminiModel("gemini-1.5-flash")).isTrue();
  }

  @Test
  public void isGeminiModel_withNonGeminiModel_returnsFalse() {
    assertThat(ModelNameUtils.isGeminiModel("text-bison")).isFalse();
  }

  @Test
  public void isGeminiModel_withPathBasedGeminiModel_returnsTrue() {
    assertThat(
            ModelNameUtils.isGeminiModel(
                "projects/test-project/locations/us-central1/publishers/google/models/gemini-1.5-pro"))
        .isTrue();
  }

  @Test
  public void isGeminiModel_withPathBasedNonGeminiModel_returnsFalse() {
    assertThat(
            ModelNameUtils.isGeminiModel(
                "projects/test-project/locations/us-central1/publishers/google/models/text-bison"))
        .isFalse();
  }

  @Test
  public void isGeminiModel_withApigeeGeminiModel_returnsTrue() {
    assertThat(ModelNameUtils.isGeminiModel("apigee/gemini-1.5-flash")).isTrue();
  }

  @Test
  public void isGeminiModel_withApigeeV1GeminiModel_returnsTrue() {
    assertThat(ModelNameUtils.isGeminiModel("apigee/v1/gemini-1.5-flash")).isTrue();
  }

  @Test
  public void isGeminiModel_withApigeeProviderGeminiModel_returnsTrue() {
    assertThat(ModelNameUtils.isGeminiModel("apigee/gemini/gemini-1.5-flash")).isTrue();
  }

  @Test
  public void isGeminiModel_withApigeeProviderVertexGeminiModel_returnsTrue() {
    assertThat(ModelNameUtils.isGeminiModel("apigee/vertex_ai/gemini-1.5-flash")).isTrue();
  }

  @Test
  public void isGeminiModel_withApigeeProviderV1GeminiModel_returnsTrue() {
    assertThat(ModelNameUtils.isGeminiModel("apigee/gemini/v1/gemini-1.5-flash")).isTrue();
  }

  @Test
  public void isGeminiModel_withApigeeProviderV1BetaGeminiModel_returnsTrue() {
    assertThat(ModelNameUtils.isGeminiModel("apigee/vertex_ai/v1beta/gemini-1.5-flash")).isTrue();
  }

  @Test
  public void isGeminiModel_withNullModel_returnsFalse() {
    assertThat(ModelNameUtils.isGeminiModel(null)).isFalse();
  }

  @Test
  public void isGeminiModel_withEmptyModel_returnsFalse() {
    assertThat(ModelNameUtils.isGeminiModel("")).isFalse();
  }

  @Test
  public void isInstanceOfGemini_withGeminiInstance_returnsTrue() {
    assertThat(ModelNameUtils.isInstanceOfGemini(new Gemini("", ""))).isTrue();
  }

  @Test
  public void isInstanceOfGemini_withNonGeminiInstance_returnsFalse() {
    assertThat(ModelNameUtils.isInstanceOfGemini(new Object())).isFalse();
  }

  @Test
  public void isInstanceOfGemini_withNullInstance_returnsFalse() {
    assertThat(ModelNameUtils.isInstanceOfGemini(null)).isFalse();
  }

  private static class GeminiSubclass extends Gemini {
    GeminiSubclass() {
      super("test-model", "test-api-key");
    }
  }

  private static class GeminiSubclassSubclass extends GeminiSubclass {}

  @Test
  public void isInstanceOfGemini_withGeminiSubclassInstance_returnsTrue() {
    assertThat(ModelNameUtils.isInstanceOfGemini(new GeminiSubclass())).isTrue();
  }

  @Test
  public void isInstanceOfGemini_withSubclassOfGeminiSubclassInstance_returnsTrue() {
    assertThat(ModelNameUtils.isInstanceOfGemini(new GeminiSubclassSubclass())).isTrue();
  }
}
