# Copyright 2026 Google LLC
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at https://www.apache.org/licenses/LICENSE-2.0
# Unless required by applicable law or agreed to in writing, software distributed under
# the License is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF
# ANY KIND, either express or implied. See the License for the specific language
# governing permissions and limitations under the License.
"""Stores events with ADK Python's DatabaseSessionService and exports the stored rows.

The rows are the fixture of PythonEventFixtureTest: events.json holds the event_data
column of each one exactly as ADK Python wrote it to SQLite. To regenerate it, from
the module directory:

  docker run --rm -v "$PWD/src/test/resources/python-v1:/fixture" python:3.12-slim \
    sh -c "pip install -q 'google-adk[db]==2.17.0' aiosqlite \
      && python /fixture/write_events.py /fixture/events.json"
"""

import asyncio
import json
import os
import sqlite3
import sys
import tempfile

import google.adk
from google.adk.events.event import Event
from google.adk.events.event import NodeInfo
from google.adk.events.event_actions import EventActions
from google.adk.events.event_actions import EventCompaction
from google.adk.models.cache_metadata import CacheMetadata
from google.adk.sessions import DatabaseSessionService
from google.adk.tools.tool_confirmation import ToolConfirmation
from google.genai import types

# Bytes whose base64 differs between the standard and the URL-safe alphabet.
BINARY = b"\xfb\xff\xfe\x00"


def events():
  return [
      Event(
          id="user-message",
          invocation_id="invocation-1",
          author="user",
          timestamp=1765360000.1,
          content=types.Content(
              role="user",
              parts=[types.Part(text="What is the weather in Prague?")],
          ),
      ),
      Event(
          id="function-call",
          invocation_id="invocation-1",
          author="weather_agent",
          timestamp=1765360001.25,
          branch="root.weather_agent",
          model_version="gemini-model",
          finish_reason=types.FinishReason.STOP,
          avg_logprobs=-0.25,
          long_running_tool_ids={"call-1"},
          custom_metadata={
              "source": "fixture",
              "score": 0.5,
              "tags": ["a", "b"],
          },
          usage_metadata=types.GenerateContentResponseUsageMetadata(
              prompt_token_count=10,
              candidates_token_count=5,
              total_token_count=15,
          ),
          content=types.Content(
              role="model",
              parts=[
                  types.Part(
                      text="Looking it up.",
                      thought=True,
                      thought_signature=BINARY,
                  ),
                  types.Part(
                      function_call=types.FunctionCall(
                          id="call-1",
                          name="get_weather",
                          args={
                              "cityName": "Prague",
                              "options": {
                                  "unitSystem": "metric",
                                  "days": [1, 2],
                              },
                              "nothing": None,
                          },
                      )
                  ),
              ],
          ),
      ),
      Event(
          id="function-response",
          invocation_id="invocation-1",
          author="weather_agent",
          timestamp=1765360002.5,
          content=types.Content(
              role="user",
              parts=[
                  types.Part(
                      function_response=types.FunctionResponse(
                          id="call-1",
                          name="get_weather",
                          response={
                              "forecastFor": {
                                  "cityName": "Prague",
                                  "degreesCelsius": 3,
                              }
                          },
                      )
                  )
              ],
          ),
          actions=EventActions(
              skip_summarization=True,
              state_delta={
                  "lastCity": "Prague",
                  "app:requests": 2,
                  "user:preferredUnit": "metric",
                  "removed": None,
                  "temp:scratch": "not stored",
              },
              artifact_delta={"forecast.png": 0},
          ),
      ),
      Event(
          id="model-answer",
          invocation_id="invocation-1",
          author="weather_agent",
          timestamp=1765360003.75,
          turn_complete=True,
          grounding_metadata=types.GroundingMetadata(
              web_search_queries=["weather Prague"]
          ),
          input_transcription=types.Transcription(
              text="weather", finished=True
          ),
          output_transcription=types.Transcription(text="cold", finished=False),
          cache_metadata=CacheMetadata(
              cache_name="cachedContents/1",
              expire_time=1765363600.5,
              fingerprint="fingerprint",
              invocations_used=1,
              contents_count=2,
              created_at=1765360000.25,
          ),
          content=types.Content(
              role="model",
              parts=[
                  types.Part(
                      inline_data=types.Blob(
                          mime_type="image/png", data=BINARY
                      ),
                      video_metadata=types.VideoMetadata(
                          start_offset="10s", end_offset="25.5s"
                      ),
                  ),
                  types.Part(text="It is 3 °C in Prague."),
              ],
          ),
      ),
      Event(
          id="workflow-output",
          invocation_id="invocation-2",
          author="workflow",
          timestamp=1765360004.0,
          isolation_scope="scope",
          output={"answer": 42, "unitSystem": "metric"},
          node_info=NodeInfo(
              path="workflow@1/node@2",
              output_for=["workflow@1"],
              message_as_output=True,
          ),
          actions=EventActions(
              transfer_to_agent="helper",
              escalate=True,
              end_of_agent=True,
              agent_state={"step": 2, "visitedNodes": ["a"]},
              rewind_before_invocation_id="invocation-0",
          ),
      ),
      Event(
          id="tool-confirmation",
          invocation_id="invocation-2",
          author="workflow",
          timestamp=1765360005.0,
          actions=EventActions(
              requested_tool_confirmations={
                  "call-2": ToolConfirmation(
                      hint="Approve?",
                      confirmed=False,
                      payload={"amountEur": 10},
                  )
              }
          ),
      ),
      Event(
          id="compaction",
          invocation_id="invocation-2",
          author="user",
          timestamp=1765360006.0,
          actions=EventActions(
              compaction=EventCompaction(
                  start_timestamp=1765360000.1,
                  end_timestamp=1765360005.5,
                  compacted_content=types.Content(
                      role="model",
                      parts=[types.Part(text="Weather was asked.")],
                  ),
              )
          ),
      ),
      Event(
          id="error",
          invocation_id="invocation-3",
          author="weather_agent",
          timestamp=1765360007.0,
          error_code="RESOURCE_EXHAUSTED",
          error_message="Quota exceeded.",
          interrupted=True,
      ),
      # A float time as Python takes it from the clock, a microsecond below a millisecond.
      Event(
          id="microseconds",
          invocation_id="invocation-3",
          author="user",
          timestamp=1765360008.122999,
          content=types.Content(
              role="user", parts=[types.Part(text="Thanks.")]
          ),
      ),
  ]


async def main(output):
  with tempfile.TemporaryDirectory() as directory:
    database = os.path.join(directory, "python-v1.db")
    service = DatabaseSessionService(f"sqlite+aiosqlite:///{database}")
    session = await service.create_session(
        app_name="app", user_id="user", session_id="session"
    )
    for event in events():
      await service.append_event(session, event)
    await service.close()
    with sqlite3.connect(database) as connection:
      rows = connection.execute(
          "SELECT id, event_data FROM events ORDER BY rowid"
      ).fetchall()
  with open(output, "w", encoding="utf-8") as fixture:
    json.dump(
        {
            "adk_python_version": google.adk.__version__,
            "events": [{"id": row[0], "event_data": row[1]} for row in rows],
        },
        fixture,
        ensure_ascii=False,
        indent=2,
    )
    fixture.write("\n")


if __name__ == "__main__":
  asyncio.run(main(sys.argv[1]))
