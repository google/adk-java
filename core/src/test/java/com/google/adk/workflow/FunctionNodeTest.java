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

package com.google.adk.workflow;

import static com.google.adk.testing.WorkflowTestNodes.dispatcher;
import static com.google.adk.testing.WorkflowTestNodes.emitter;
import static com.google.adk.workflow.WorkflowResumeTesting.answer;
import static com.google.adk.workflow.WorkflowResumeTesting.captureInput;
import static com.google.adk.workflow.WorkflowResumeTesting.go;
import static com.google.adk.workflow.WorkflowResumeTesting.instantRetry;
import static com.google.adk.workflow.WorkflowResumeTesting.longRunningAsk;
import static com.google.adk.workflow.WorkflowResumeTesting.onlyRequest;
import static com.google.adk.workflow.WorkflowResumeTesting.replyInput;
import static com.google.adk.workflow.WorkflowResumeTesting.requestAnswer;
import static com.google.adk.workflow.WorkflowResumeTesting.requestResult;
import static com.google.adk.workflow.WorkflowResumeTesting.retrying;
import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.google.common.collect.ImmutableMap.toImmutableMap;
import static com.google.common.collect.MoreCollectors.onlyElement;
import static com.google.common.truth.Truth.assertThat;
import static com.google.common.truth.Truth.assertWithMessage;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static java.util.stream.Collectors.joining;
import static org.junit.Assert.assertThrows;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonAnyGetter;
import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonIdentityInfo;
import com.fasterxml.jackson.annotation.JsonIdentityReference;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.fasterxml.jackson.annotation.JsonValue;
import com.fasterxml.jackson.annotation.Nulls;
import com.fasterxml.jackson.annotation.ObjectIdGenerators;
import com.fasterxml.jackson.annotation.OptBoolean;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.ser.std.ToStringSerializer;
import com.fasterxml.jackson.databind.util.StdConverter;
import com.google.adk.agents.AgentMode;
import com.google.adk.agents.Context;
import com.google.adk.agents.InvocationContext;
import com.google.adk.agents.LlmAgent;
import com.google.adk.apps.App;
import com.google.adk.events.Event;
import com.google.adk.events.EventActions;
import com.google.adk.events.ToolConfirmation;
import com.google.adk.models.LlmResponse;
import com.google.adk.plugins.BasePlugin;
import com.google.adk.runner.Runner;
import com.google.adk.sessions.BaseSessionService;
import com.google.adk.sessions.GetSessionConfig;
import com.google.adk.sessions.InMemorySessionService;
import com.google.adk.sessions.ListEventsResponse;
import com.google.adk.sessions.ListSessionsResponse;
import com.google.adk.sessions.Session;
import com.google.adk.testing.TestLlm;
import com.google.adk.testing.TestNode;
import com.google.adk.testing.TestUtils;
import com.google.adk.tools.BaseTool;
import com.google.adk.tools.FunctionTool;
import com.google.adk.tools.ToolContext;
import com.google.adk.workflow.WorkflowResumeTesting.JsonSessionService;
import com.google.adk.workflow.WorkflowResumeTesting.WorkflowSession;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.util.concurrent.Uninterruptibles;
import com.google.genai.JsonSerializable;
import com.google.genai.types.Content;
import com.google.genai.types.FinishReason;
import com.google.genai.types.FunctionCall;
import com.google.genai.types.Operation;
import com.google.genai.types.Part;
import com.google.genai.types.Schema;
import com.google.genai.types.Type;
import com.google.genai.types.VideoMetadata;
import io.opentelemetry.context.ContextKey;
import io.opentelemetry.context.Scope;
import io.reactivex.rxjava3.core.BackpressureStrategy;
import io.reactivex.rxjava3.core.Completable;
import io.reactivex.rxjava3.core.CompletableObserver;
import io.reactivex.rxjava3.core.Flowable;
import io.reactivex.rxjava3.core.Maybe;
import io.reactivex.rxjava3.core.Scheduler;
import io.reactivex.rxjava3.core.Single;
import io.reactivex.rxjava3.disposables.Disposable;
import io.reactivex.rxjava3.plugins.RxJavaPlugins;
import io.reactivex.rxjava3.schedulers.Schedulers;
import io.reactivex.rxjava3.subscribers.TestSubscriber;
import java.io.IOException;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Predicate;
import org.jspecify.annotations.Nullable;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Tests {@link FunctionNode} through a {@link Runner}, with the workflow as the app's root. */
@RunWith(JUnit4.class)
public final class FunctionNodeTest {

  private static final String APP = "app";
  private static final String USER = "user";
  private static final String TRANSFER_CONFIRMATION = "wf_tool_confirmation:wf@1/transfer@1";
  private static final String PARENT_CONFIRMATION = "wf_tool_confirmation:wf@1/parent@1";
  private static final String CHILD_TRANSFER_CONFIRMATION =
      "wf_tool_confirmation:wf@1/parent@1/transfer@1";
  private static final String PAY_CONFIRMATION = "wf_tool_confirmation:wf@1/pay@1";
  private static final ImmutableMap<String, String> REJECTED =
      ImmutableMap.of("error", "This tool call is rejected.");
  private static final Duration SLOW_APPEND = Duration.ofMillis(100);

  /** Runs work inline on the calling thread, as a direct executor does. */
  private static final Scheduler DIRECT = Schedulers.from(Runnable::run);

  private static final Schema ANY = Schema.builder().build();
  private static final Schema STRING = typed(Type.Known.STRING);
  private static final Schema INTEGER = typed(Type.Known.INTEGER);
  private static final Schema ORDER =
      object(ImmutableMap.of("id", STRING, "quantity", INTEGER), "id", "quantity");

  record Order(String id, int quantity) {}

  record Price(Number amount) {}

  record Reply(String id, Content content) {}

  record Ticket(String id, Optional<String> tag, @Nullable String note) {}

  record Badge(String id, @JsonIgnore int rank) {}

  /** A record that counts its instances, to show whether the node converted a value to it. */
  record Constructed(String id) {
    static final AtomicInteger instances = new AtomicInteger();

    Constructed {
      instances.incrementAndGet();
    }
  }

  /** A record whose construction blocks until interrupted, to cancel a node while it decodes. */
  record SlowToDecode(String id) {
    /** Counts down when a construction starts. A test replaces it before each use. */
    static volatile CountDownLatch decoding = new CountDownLatch(1);

    SlowToDecode {
      decoding.countDown();
      try {
        Thread.sleep(60_000);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }
  }

  @JsonInclude(JsonInclude.Include.NON_NULL)
  record Parcel(String id, String note) {}

  record Coupon(String code, @JsonProperty(isRequired = OptBoolean.FALSE) String owner) {}

  record Label(String text, @DeclaredNullness.Nullable String hint) {}

  /** A class that reads a secret it never writes, since it has no getter for it. */
  static final class Stamp {
    private final String code;
    private final String secret;

    @JsonCreator
    Stamp(@JsonProperty("code") String code, @JsonProperty("secret") String secret) {
      this.code = code;
      this.secret = secret;
    }

    public String getCode() {
      return code;
    }
  }

  /** Holds a declaration annotation named like the {@code @Nullable} of other packages. */
  static final class DeclaredNullness {
    @Retention(RetentionPolicy.RUNTIME)
    @interface Nullable {}

    private DeclaredNullness() {}
  }

  record UserId(String id) {}

  record Tag(@JsonValue String name) {}

  record Section(@JsonProperty("section_name") String sectionName, String content) {}

  record Box<T>(T item) {}

  @JsonTypeInfo(use = JsonTypeInfo.Id.NAME)
  @JsonSubTypes(@JsonSubTypes.Type(value = Circle.class, name = "circle"))
  interface Shape {}

  record Circle(double radius) implements Shape {}

  /** An interface port type without a creator, which has no single JSON shape. */
  interface Decision {}

  /** An Immutables-style value type: abstract, read through the concrete class it names. */
  @JsonDeserialize(as = SimpleRange.class)
  abstract static class Range {
    @JsonProperty("low")
    abstract int low();

    @JsonProperty("high")
    abstract int high();
  }

  static final class SimpleRange extends Range {
    private final int low;
    private final int high;

    @JsonCreator
    SimpleRange(@JsonProperty("low") int low, @JsonProperty("high") int high) {
      this.low = low;
      this.high = high;
    }

    @Override
    int low() {
      return low;
    }

    @Override
    int high() {
      return high;
    }
  }

  /** An AutoValue-style value type: abstract, with a static creator. */
  abstract static class Point {
    @JsonProperty("x")
    abstract int x();

    @JsonCreator
    static Point create(@JsonProperty("x") int x) {
      return new AutoPoint(x);
    }
  }

  static final class AutoPoint extends Point {
    private final int x;

    AutoPoint(int x) {
      this.x = x;
    }

    @Override
    int x() {
      return x;
    }
  }

  /** A value type that Jackson writes as a single string through {@code @JsonValue}. */
  static final class OrderId {
    private final String value;

    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    OrderId(String value) {
      this.value = value;
    }

    @JsonValue
    String value() {
      return value;
    }
  }

  /** A class Jackson writes as an object and reads through a delegating map creator. */
  static final class Bag {
    private final ImmutableMap<String, Object> values;

    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    Bag(Map<String, Object> values) {
      this.values = ImmutableMap.copyOf(values);
    }

    public Object getName() {
      return values.get("name");
    }
  }

  /** A class Jackson reads but cannot write, since it has no getters. */
  static final class Token {
    @SuppressWarnings("unused")
    private final String secret;

    @JsonCreator
    Token(@JsonProperty("secret") String secret) {
      this.secret = secret;
    }
  }

  /** A class Jackson cannot create: its only constructor takes unannotated parameters. */
  static final class NoCreator {
    public final String label;

    public NoCreator(String label, int unused) {
      this.label = label;
    }
  }

  /** A class Jackson cannot write, since it has no properties. */
  static final class NoProperties {}

  /** A genai type genai's mapper cannot write, since it has no properties. */
  static final class GenaiNoProperties extends JsonSerializable {}

  /** A class Jackson writes as an object but can create only from a string. */
  static final class StringOnly {
    private final String value;

    StringOnly(String value) {
      this.value = value;
    }

    public String getValue() {
      return value;
    }
  }

  /** A genai type, which genai's mapper writes as an object but can create only from a string. */
  static final class GenaiStringOnly extends JsonSerializable {
    private final String value;

    GenaiStringOnly(String value) {
      this.value = value;
    }

    public String getValue() {
      return value;
    }
  }

  record Note(
      String title,
      int pages,
      Optional<String> subtitle,
      @Nullable String body,
      @OtherNullness.Nullable String footer) {}

  /** A record whose JSON form renames one property, ignores one and does not require two. */
  record Draft(
      @JsonProperty("section_name") String sectionName,
      @JsonProperty(isRequired = OptBoolean.FALSE) String content,
      @JsonProperty(isRequired = OptBoolean.FALSE) int priority,
      @JsonIgnore String notes) {}

  enum Status {
    OPEN,
    SHIPPED
  }

  record Shipment(Status status, Order order, List<Order> history, Map<String, Order> byId) {}

  enum Color {
    @JsonProperty("red")
    RED,
    @JsonProperty("dark-blue")
    BLUE
  }

  /** An enum that Jackson writes as a number. */
  enum Level {
    LOW(1),
    HIGH(2);

    private final int code;

    Level(int code) {
      this.code = code;
    }

    @JsonValue
    int code() {
      return code;
    }
  }

  /** A record that also writes the entries of a map as keys of its own. */
  record Tagged(String name) {
    @JsonAnyGetter
    ImmutableMap<String, Object> extra() {
      return ImmutableMap.of("k", 1);
    }
  }

  /** A class whose any-setter takes keys it does not declare. */
  static final class Catchall {
    public String id;

    @JsonAnySetter
    void put(String key, Object value) {}
  }

  /** A class with two any-setters, which Jackson rejects. */
  static final class TwoCatchalls {
    public String id;

    @JsonAnySetter
    void put(String key, Object value) {}

    @JsonAnySetter
    void add(String key, Object value) {}
  }

  record Flat(String label, @JsonUnwrapped Order order) {}

  @JsonFormat(shape = JsonFormat.Shape.ARRAY)
  record Pair(int x, int y) {}

  /** A user record that holds an event. */
  record Envelope(String id, Event event) {}

  /** Written as its ordinal wherever it appears, as its numeric shape asks. */
  @JsonFormat(shape = JsonFormat.Shape.NUMBER)
  enum Rank {
    LOW,
    HIGH
  }

  /** Each field is written as a number, through the numeric shape on its type or on itself. */
  record Voucher(
      Rank rank,
      @JsonFormat(shape = JsonFormat.Shape.NUMBER) Status status,
      @JsonFormat(shape = JsonFormat.Shape.NUMBER) boolean open,
      @JsonFormat(shape = JsonFormat.Shape.NUMBER) Boolean paid) {}

  /** An ARRAY shape makes Jackson write the enum as its ordinal but the boolean as a boolean. */
  record Listed(
      @JsonFormat(shape = JsonFormat.Shape.ARRAY) Status status,
      @JsonFormat(shape = JsonFormat.Shape.ARRAY) boolean lit) {}

  /** Each field is written as a string. */
  record Quoted(
      @JsonFormat(shape = JsonFormat.Shape.STRING) int count,
      @JsonFormat(shape = JsonFormat.Shape.STRING) long id,
      @JsonFormat(shape = JsonFormat.Shape.STRING) double price,
      @JsonFormat(shape = JsonFormat.Shape.STRING) boolean paid) {}

  /** Jackson writes a char as text even under a numeric shape. */
  record Initials(
      @JsonFormat(shape = JsonFormat.Shape.NUMBER) char first,
      @JsonFormat(shape = JsonFormat.Shape.NUMBER) Character last) {}

  /** Written as its {@code @JsonValue} string. */
  enum Answer {
    YES("y"),
    NO("n");

    private final String code;

    Answer(String code) {
      this.code = code;
    }

    @JsonValue
    String code() {
      return code;
    }
  }

  static final class Shuffled extends StdConverter<Enum<?>, Integer> {
    private static final ImmutableMap<Enum<?>, Integer> CODES =
        ImmutableMap.<Enum<?>, Integer>of(
            Coded.A, 0, Coded.B, 2, Coded.C, 1, Coded.D, 3, Rank.LOW, 0, Rank.HIGH, 2);

    @Override
    public Integer convert(Enum<?> value) {
      return CODES.get(value);
    }
  }

  /** Written as ordinals 0, 2, 1, 3: only the first and last write their own index. */
  @JsonSerialize(converter = Shuffled.class)
  enum Coded {
    A,
    B,
    C,
    D
  }

  /** A field whose own converter writes {@link Rank#HIGH} as 2, not as its ordinal. */
  record Flipped(@JsonSerialize(converter = Shuffled.class) Rank rank) {}

  /** Its converter takes an Integer, so Jackson fails to write it. */
  @JsonSerialize(converter = NumberToText.class)
  enum Unwritable {
    ONE
  }

  /** Written with a padded name, which it reads back. */
  enum Padded {
    @JsonProperty(" a")
    A
  }

  /** Holds an array in a field, since a record component should not be an array. */
  static final class Counts {
    @JsonSetter(nulls = Nulls.AS_EMPTY, contentNulls = Nulls.SKIP)
    @JsonFormat(with = JsonFormat.Feature.ACCEPT_SINGLE_VALUE_AS_ARRAY)
    public int[] values;
  }

  /** A polymorphic base type with a property of its own. */
  @JsonTypeInfo(use = JsonTypeInfo.Id.NAME)
  abstract static class Pet {
    public String name;
  }

  @JsonIdentityInfo(generator = ObjectIdGenerators.IntSequenceGenerator.class)
  record Ref(String label) {}

  /** A record whose properties have no fixed JSON type. */
  record Irregular(
      @JsonSerialize(using = ToStringSerializer.class) long id,
      @JsonSerialize(contentUsing = ToStringSerializer.class) List<Integer> codes,
      @JsonFormat(shape = JsonFormat.Shape.STRING) int count,
      @JsonTypeInfo(use = JsonTypeInfo.Id.NAME) Order typed,
      @JsonTypeInfo(use = JsonTypeInfo.Id.NAME) List<Order> typedOrders,
      @JsonIdentityInfo(generator = ObjectIdGenerators.IntSequenceGenerator.class)
          @JsonIdentityReference(alwaysAsId = true)
          Order byId,
      Tagged tagged,
      Catchall catchall,
      TwoCatchalls twoCatchalls,
      Flat flat,
      Pair pair,
      Ref ref,
      Pet pet,
      Level level,
      Instant at,
      Object raw,
      List<Pet> pets) {}

  record Measure(Number amount, CharSequence unit) {}

  /** A record whose JSON form may omit all but two keys. */
  record Sparse(
      @JsonInclude(JsonInclude.Include.NON_EMPTY) String text,
      @JsonInclude(JsonInclude.Include.NON_DEFAULT) int count,
      @JsonInclude(JsonInclude.Include.NON_ABSENT) Optional<String> model,
      @JsonInclude(JsonInclude.Include.NON_NULL) Optional<String> label,
      @JsonSerialize(converter = NumberToText.class) int code,
      String plain) {}

  /** A record whose class-level inclusion omits only the keys that can be null. */
  @JsonInclude(JsonInclude.Include.NON_NULL)
  record Counted(int count, String label, @Nullable String note, Optional<String> tag) {}

  record Aliased(@JsonAlias("qty") int quantity) {}

  /** A record whose inclusions may omit keys, though none of its values can be null or empty. */
  record Lenient(
      @JsonInclude(JsonInclude.Include.NON_ABSENT) String id,
      @JsonInclude(JsonInclude.Include.NON_EMPTY) int count,
      @JsonInclude(JsonInclude.Include.NON_EMPTY) Order order,
      @JsonInclude(JsonInclude.Include.NON_DEFAULT) Status status) {}

  /** A record that reads a password it never writes, and writes a role it never reads. */
  record Login(
      String user,
      @JsonProperty(access = JsonProperty.Access.WRITE_ONLY) String password,
      @JsonProperty(access = JsonProperty.Access.READ_ONLY) String role) {}

  /** A class whose creator parameter has no getter or field, so the mapper never writes it. */
  static final class Greeting {
    public final String text;

    @JsonCreator
    Greeting(@JsonProperty("name") String name) {
      this.text = "hi " + name;
    }
  }

  record Strict(@JsonProperty(required = true) @Nullable String id) {}

  /** A field marked required, which Jackson does not enforce outside a creator. */
  static final class MarkedField {
    @JsonProperty(required = true)
    public @Nullable String id;
  }

  /** A setter marked required, which Jackson does not enforce outside a creator. */
  static final class MarkedSetter {
    private @Nullable String id;

    public @Nullable String getId() {
      return id;
    }

    @JsonProperty(required = true)
    public void setId(@Nullable String id) {
      this.id = id;
    }
  }

  record AliasedMarked(
      @JsonProperty(value = "quantity", required = true) @JsonAlias("qty") int q) {}

  static final class NumberToText extends StdConverter<Integer, String> {
    @Override
    public String convert(Integer value) {
      return value.toString();
    }
  }

  /** A class whose field alone is annotated nullable. */
  static final class Memo {
    private @Nullable String note;

    public String getNote() {
      return note;
    }
  }

  /** A class whose creator parameter alone is annotated nullable. */
  static final class Signed {
    public final String name;

    @JsonCreator
    Signed(@JsonProperty("name") @Nullable String name) {
      this.name = name;
    }
  }

  /** A record whose explicit accessor drops its component's annotation. */
  record Remark(@Nullable String note) {
    @Override
    public String note() {
      return note;
    }
  }

  record FullOrder(String id, double total, String note) {}

  record BasicOrder(String id, double total) {}

  record OrderWithOptionalNote(String id, double total, @Nullable String note) {}

  /** A record that writes a total it derives, and so does not read. */
  record Invoice(String id, int quantity) {
    public int getTotal() {
      return quantity * 10;
    }
  }

  /** A record that holds an {@link Invoice}, so it writes a nested total it never reads. */
  record InvoiceLine(String label, Invoice invoice) {}

  /** A record whose {@code total} collides with {@link Invoice}'s derived total, as a string. */
  record Quote(String id, int quantity, String total) {}

  /** A record with {@link Order}'s keys, whose quantity is a string. */
  record Stock(String id, String quantity) {}

  /** A class that writes its label under another name than the one its setter reads. */
  static final class Slip {
    private @Nullable String text;

    public @Nullable String getLabel() {
      return text;
    }

    public void setLable(String label) {
      this.text = label;
    }
  }

  /** A class that writes a count but reads nothing, as it has no setter or creator. */
  static final class Tally {
    private int n = 3;

    public int getCount() {
      return n;
    }
  }

  /** A record that holds a {@link Tally}, so it writes a nested count it never reads. */
  record TallyLine(String id, Tally tally) {}

  record Customer(@Nullable String email) {}

  record Creds(String user, String password) {}

  /** A class with a property it only reads, by a setter. */
  static final class Notepad {
    public String id;

    public void setNote(String note) {}
  }

  record FlatOut(String label, String id, int quantity) {}

  record Qty(int qty) {}

  @JsonInclude(JsonInclude.Include.NON_DEFAULT)
  record Count(int count) {}

  @JsonInclude(JsonInclude.Include.NON_EMPTY)
  record Tags(String text, List<String> tags) {}

  /** A record whose nested record NON_DEFAULT still writes. */
  @JsonInclude(JsonInclude.Include.NON_DEFAULT)
  record Packed(int count, Order order) {}

  /** A record whose property-level inclusion overrides its class's. */
  @JsonInclude(JsonInclude.Include.NON_EMPTY)
  record Overridden(@JsonInclude(JsonInclude.Include.ALWAYS) String text, String note) {}

  /** A class whose NON_DEFAULT omits any value equal to its field's initializer. */
  @JsonInclude(JsonInclude.Include.NON_DEFAULT)
  static final class Defaults {
    public Status status = Status.OPEN;
    public Order order = new Order("a1", 1);
  }

  record View(Status status, Order order) {}

  @JsonInclude(JsonInclude.Include.NON_EMPTY)
  record Labeled(@JsonProperty(required = true) String label, int n) {}

  /** A class that writes its order unwrapped and has two setters for it. */
  static final class OverFlat {
    public String label;

    @JsonUnwrapped
    public Order getOrder() {
      return new Order("a1", 1);
    }

    public void setOrder(Order order) {}

    public void setOrder(Map<String, Object> order) {}
  }

  /** A class that reads its unwrapped order through a setter. */
  static final class SetterFlat {
    public String label;

    @JsonUnwrapped
    public void setOrder(Order order) {}
  }

  record Authored(String author) {}

  record TreeNode(String label, List<TreeNode> children) {}

  record Leave(LocalDate day) {}

  /** Holds a declaration annotation named like the {@code @Nullable} of other packages. */
  static final class OtherNullness {
    @Retention(RetentionPolicy.RUNTIME)
    @interface Nullable {}

    private OtherNullness() {}
  }

  @Test
  public void of_recordPortFedAMap_readsTheRecord() {
    // A map output feeds a record port.
    FunctionNode<Content, Object> makeOrder =
        FunctionNodes.of(
            "make_order",
            Content.class,
            Object.class,
            (ctx, message) -> ImmutableMap.of("id", "a1", "quantity", 3));
    FunctionNode<Order, String> describe =
        FunctionNodes.of(
            "describe",
            Order.class,
            String.class,
            (ctx, order) -> order.id() + " x" + order.quantity());

    RunResult result = run(chain(makeOrder, describe));

    result.assertCompleted();
    assertThat(result.outputAt("wf@1/describe@1")).isEqualTo("a1 x3");
    assertThat(result.outputAt("wf@1/make_order@1"))
        .isEqualTo(ImmutableMap.of("id", "a1", "quantity", 3));
  }

  @Test
  public void of_recordPort_readsTheSameRecordFromTheStoredJsonForm() {
    // A session read back from JSON hands a successor its own number types.
    FunctionNode<Content, Order> makeOrder =
        FunctionNodes.of(
            "make_order", Content.class, Order.class, (ctx, message) -> new Order("a1", 3));
    FunctionNode<Order, String> describe =
        FunctionNodes.of(
            "describe",
            Order.class,
            String.class,
            (ctx, order) -> order.id() + " x" + order.quantity());
    RunResult live = run(chain(makeOrder, describe));
    Event liveOutput = live.outputEventAt("wf@1/make_order@1");
    Object stored = Event.fromJson(liveOutput.toJson()).output().get();
    Node replay = emitter("make_order", stored);

    RunResult fromStored = run(chain(replay, describe));

    fromStored.assertCompleted();
    assertThat(fromStored.outputAt("wf@1/describe@1")).isEqualTo(live.outputAt("wf@1/describe@1"));
  }

  @Test
  public void of_recordOutput_equalsItsStoredJsonForm() {
    // An untyped successor must see the same number types live and after a resume.
    FunctionNode<Content, Order> makeOrder =
        FunctionNodes.of(
            "make_order", Content.class, Order.class, (ctx, message) -> new Order("a1", 3));

    Event liveOutput = run(chain(makeOrder)).outputEventAt("wf@1/make_order@1");

    assertThat(liveOutput.output()).hasValue(Event.fromJson(liveOutput.toJson()).output().get());
  }

  @Test
  public void builder_bodyDelegatingItsOutput_outputsTheChildsOutputWrittenAsO() {
    AtomicReference<Object> received = new AtomicReference<>();
    FunctionNode<Object, Void> read =
        FunctionNodes.of(
            "read",
            Object.class,
            Void.class,
            (ctx, input) -> {
              received.set(input);
              return null;
            });
    Map<String, @Nullable Object> asTicket = new HashMap<>();
    asTicket.put("id", "a1");
    asTicket.put("tag", null);
    asTicket.put("note", null);

    RunResult result = run(chain(delegating(Ticket.class, ImmutableMap.of("id", "a1")), read));

    result.assertCompleted();
    assertThat(result.outputAt("wf@1/router@1/child@1")).isEqualTo(ImmutableMap.of("id", "a1"));
    assertThat(result.outputAt("wf@1/router@1")).isEqualTo(asTicket);
    assertThat(result.storedOutputAt("wf@1/router@1")).isEqualTo(asTicket);
    assertThat(received.get()).isEqualTo(asTicket);
  }

  @Test
  public void builder_bodyRerunOnResume_writesTheReplayedDelegatedOutputAsO() {
    // The body asks after delegating, so the answer reruns it and the child replays its output.
    FunctionNode<Content, Ticket> router =
        FunctionNodes.builder(Content.class, Ticket.class)
            .name("router")
            .rerunOnResume(true)
            .body(
                (ctx, message) -> {
                  Object unusedOutput =
                      ctx.runNode(
                              emitter("child", ImmutableMap.of("id", "a1")),
                              null,
                              RunNodeConfig.builder().useAsOutput(true).build())
                          .blockingGet();
                  Object unusedAnswer =
                      ctx.runNode(
                              longRunningAsk("ask", "ask_1"),
                              null,
                              RunNodeConfig.builder().runId("a").build())
                          .blockingGet();
                  return null;
                })
            .build();
    WorkflowSession session = new WorkflowSession(chain(router, captureInput("reply")));
    session.advance(go());
    Map<String, @Nullable Object> asTicket = new HashMap<>();
    asTicket.put("id", "a1");
    asTicket.put("tag", null);
    asTicket.put("note", null);

    ImmutableList<Event> events = session.turn(answer("ask_1", ImmutableMap.of("ok", true)));

    assertThat(events.stream().filter(e -> e.errorCode().isPresent())).isEmpty();
    Event routerOutput = WorkflowResumeTesting.outputEventAt(events, "wf@1/router@1");
    assertThat(routerOutput.output()).hasValue(asTicket);
    assertThat(Event.fromJson(routerOutput.toJson()).output()).hasValue(asTicket);
    assertThat(replyInput(events)).isEqualTo(asTicket);
  }

  @Test
  public void resume_bodyRunningChildren_sendsItsEventsAgainAndReplaysTheFinishedChild() {
    // Arrange: the body sends a message, runs first, then asker, which pauses.
    AtomicInteger firstRuns = new AtomicInteger();
    FunctionNode<Object, String> first =
        FunctionNodes.of(
            "first",
            Object.class,
            String.class,
            (ctx, input) -> {
              firstRuns.incrementAndGet();
              return "a_out";
            });
    Node asker = longRunningAsk("asker", "name_1");
    FunctionNode<Content, Object> parent =
        FunctionNodes.builder(Content.class, Object.class)
            .name("parent")
            .rerunOnResume(true)
            .body((ctx, message) -> {
              ctx.emit(text("working"));
              Object firstOutput = ctx.runNode(first).blockingGet();
              Object answer = ctx.runNode(asker, firstOutput).blockingGet();
              // Arrays.asList takes a null answer, so a missed pause shows as an early output.
              return Arrays.asList(firstOutput, answer);
            })
            .build();
    WorkflowSession session = new WorkflowSession(chain(parent, captureInput("reply")));
    ImmutableList<Event> paused = session.turn(go());
    ImmutableMap<String, Object> details = ImmutableMap.of("name", "John");

    ImmutableList<Event> events = session.turn(answer("name_1", details));

    assertThat(
            paused.stream().filter(e -> e.output().isPresent()).map(WorkflowResumeTesting::pathOf))
        .doesNotContain("wf@1/parent@1");
    assertThat(paused.stream().flatMap(e -> e.content().stream()).map(Content::text))
        .contains("working");
    assertThat(events.stream().flatMap(e -> e.content().stream()).map(Content::text))
        .contains("working");
    assertThat(firstRuns.get()).isEqualTo(1);
    assertThat(replyInput(events)).isEqualTo(ImmutableList.of("a_out", details));
  }

  @Test
  public void builder_eventBodyDelegatingARecord_outputsItsJsonForm() {
    RunResult result = run(chain(delegating(Event.class, new Order("a1", 3))));

    result.assertCompleted();
    assertThat(result.outputAt("wf@1/router@1"))
        .isEqualTo(ImmutableMap.of("id", "a1", "quantity", 3));
    assertThat(result.storedOutputAt("wf@1/router@1")).isEqualTo(result.outputAt("wf@1/router@1"));
  }

  @Test
  public void builder_stringBodyDelegatingAMessage_outputsItsText() {
    RunResult result = run(chain(delegating(String.class, Content.fromParts(Part.fromText("hi")))));

    result.assertCompleted();
    assertThat(result.outputAt("wf@1/router@1")).isEqualTo("hi");
    assertThat(result.storedOutputAt("wf@1/router@1")).isEqualTo("hi");
  }

  @Test
  public void builder_bodyDelegatingAnOutputAlreadyWrittenAsO_sendsOnlyTheChildsEvent() {
    ImmutableMap<String, Object> order = ImmutableMap.of("id", "a1", "quantity", 3);

    RunResult result = run(chain(delegating(Order.class, order)));

    result.assertCompleted();
    assertThat(result.eventsAt("wf@1/router@1").stream().filter(e -> e.output().isPresent()))
        .isEmpty();
    assertThat(result.outputAt("wf@1/router@1/child@1")).isEqualTo(order);
  }

  @Test
  public void builder_bodyDelegatingAnOutputThatIsNotAnO_fails() {
    RunResult result = run(chain(delegating(Order.class, "x")));

    assertThat(result.errorMessage("IllegalArgumentException"))
        .contains("output of node 'router' does not match");
  }

  @Test
  public void builder_contentBodyDelegatingAValueWithAnUnknownKey_fails() {
    // Arrange
    ImmutableMap<String, Object> message =
        ImmutableMap.of("parts", ImmutableList.of(ImmutableMap.of("text", "hi", "extra", 1)));

    // Act
    RunResult result = run(chain(delegating(Content.class, message)));

    // Assert
    assertThat(result.errorMessage("IllegalArgumentException"))
        .isEqualTo(
            "validation error: output of node 'router' does not match "
                + Content.class.getName()
                + ".");
  }

  @Test
  public void of_partListBodyReturningAnUnknownKey_fails() {
    // Arrange: an unchecked cast lets a map with an unknown key into the list.
    Map<String, Object> part = new HashMap<>();
    part.put("text", "hi");
    part.put("extra", 1);
    @SuppressWarnings("unchecked")
    List<Part> parts = (List<Part>) (List<?>) ImmutableList.of(part);
    FunctionNode<Content, List<Part>> node =
        FunctionNodes.of(
            "parts", Content.class, new TypeReference<List<Part>>() {}, (ctx, m) -> parts);

    // Act
    RunResult result = run(chain(node));

    // Assert
    assertThat(result.errorMessage("IllegalArgumentException"))
        .isEqualTo(
            "output of node 'parts' does not match java.util.List<" + Part.class.getName() + ">.");
  }

  @Test
  public void builder_voidBodyDelegatingItsOutput_fails() {
    RunResult result = run(chain(delegating(Void.class, "x")));

    assertThat(result.errorMessage("IllegalArgumentException"))
        .contains("node 'router' declares no output (Void)");
  }

  @Test
  public void of_primitivePort_readsTheBoxedValue() {
    FunctionNode<Content, Integer> three =
        FunctionNodes.of("three", Content.class, Integer.class, (ctx, message) -> 3);
    FunctionNode<Integer, Integer> increment =
        FunctionNodes.of("increment", int.class, Integer.class, (ctx, n) -> n + 1);

    RunResult result = run(chain(three, increment));

    result.assertCompleted();
    assertThat(result.outputAt("wf@1/increment@1")).isEqualTo(4);
  }

  @Test
  public void of_bodyReturningAContent_outputsItsJsonForm() {
    FunctionNode<Content, Content> reply =
        FunctionNodes.of(
            "reply",
            Content.class,
            Content.class,
            (ctx, message) -> Content.fromParts(Part.fromText("hi")));

    RunResult result = run(chain(reply));

    // A returned Content is the output, not a message.
    result.assertCompleted();
    Event event = result.outputEventAt("wf@1/reply@1");
    assertThat(event.content()).isEmpty();
    assertThat(event.output())
        .hasValue(
            ImmutableMap.of(
                "parts", ImmutableList.of(ImmutableMap.of("text", "hi")), "role", "user"));
  }

  @Test
  public void of_bodyReturningAnEventWithARecordOutput_sendsItsJsonForm() {
    FunctionNode<Content, Event> order =
        FunctionNodes.of(
            "order",
            Content.class,
            Event.class,
            (ctx, message) -> Event.builder().output(new Order("a1", 3)).build());

    RunResult result = run(chain(order));

    result.assertCompleted();
    assertThat(result.outputAt("wf@1/order@1"))
        .isEqualTo(ImmutableMap.of("id", "a1", "quantity", 3));
  }

  @Test
  public void of_bodyThatThrows_failsTheNodeWithItsException() {
    FunctionNode<Content, String> broken =
        FunctionNodes.of(
            "broken",
            Content.class,
            String.class,
            (ctx, message) -> {
              throw new IOException("down");
            });

    RunResult result = run(chain(broken));

    assertThat(result.errorMessage("IOException")).isEqualTo("down");
  }

  @Test
  public void of_blockingSiblingsWaitingForEachOther_bothFinish() {
    // Each body blocks until the other has started, which needs two threads.
    CountDownLatch leftStarted = new CountDownLatch(1);
    CountDownLatch rightStarted = new CountDownLatch(1);
    AtomicBoolean leftSawRight = new AtomicBoolean();
    AtomicBoolean rightSawLeft = new AtomicBoolean();
    FunctionNode<Content, Void> left =
        FunctionNodes.of(
            "left",
            Content.class,
            Void.class,
            (ctx, message) -> {
              leftStarted.countDown();
              leftSawRight.set(rightStarted.await(5, SECONDS));
              return null;
            });
    FunctionNode<Content, Void> right =
        FunctionNodes.of(
            "right",
            Content.class,
            Void.class,
            (ctx, message) -> {
              rightStarted.countDown();
              rightSawLeft.set(leftStarted.await(5, SECONDS));
              return null;
            });
    Workflow workflow =
        Workflow.builder()
            .name("wf")
            .edges(new Edge(Start.INSTANCE, left), new Edge(Start.INSTANCE, right))
            .build();

    RunResult result = run(workflow);

    result.assertCompleted();
    assertThat(leftSawRight.get()).isTrue();
    assertThat(rightSawLeft.get()).isTrue();
  }

  @Test
  @SuppressWarnings("rawtypes") // A Class port for a map is raw.
  public void of_mapPortFedAMap_getsTheJsonObject() {
    // A map output feeds a map port.
    FunctionNode<Content, Object> makeParams =
        FunctionNodes.of(
            "make_params",
            Content.class,
            Object.class,
            (ctx, message) -> ImmutableMap.of("p1", "value1", "p2", 100));
    FunctionNode<Map, String> describe =
        FunctionNodes.of(
            "describe",
            Map.class,
            String.class,
            (ctx, params) -> "p1=" + params.get("p1") + ", p2=" + params.get("p2"));

    RunResult result = run(chain(makeParams, describe));

    result.assertCompleted();
    assertThat(result.outputAt("wf@1/describe@1")).isEqualTo("p1=value1, p2=100");
  }

  @Test
  public void of_recordOutput_isItsJsonForm() {
    FunctionNode<Content, Order> makeOrder =
        FunctionNodes.of(
            "make_order", Content.class, Order.class, (ctx, message) -> new Order("a1", 3));

    RunResult result = run(chain(makeOrder));

    result.assertCompleted();
    assertThat(result.outputAt("wf@1/make_order@1"))
        .isEqualTo(ImmutableMap.of("id", "a1", "quantity", 3));
  }

  @Test
  public void of_bodiesReturningAValueOrNothing_outputWhatTheyReturn() {
    FunctionNode<Content, String> hello =
        FunctionNodes.of("hello", Content.class, String.class, (ctx, message) -> "Hello");
    FunctionNode<String, Void> silent =
        FunctionNodes.of("silent", String.class, Void.class, (ctx, text) -> null);

    RunResult result = run(chain(hello, silent));

    result.assertCompleted();
    assertThat(result.outputAt("wf@1/hello@1")).isEqualTo("Hello");
    assertThat(result.eventsAt("wf@1/silent@1")).isEmpty();
  }

  @Test
  @SuppressWarnings("rawtypes") // A Class port for a list is raw.
  public void of_listPortWithoutItemType_getsTheJsonList() {
    FunctionNode<Content, List> makeList =
        FunctionNodes.of(
            "make_list", Content.class, List.class, (ctx, message) -> ImmutableList.of(1, 2));
    FunctionNode<List, String> describe =
        FunctionNodes.of("describe", List.class, String.class, (ctx, list) -> "list=" + list);

    RunResult result = run(chain(makeList, describe));

    result.assertCompleted();
    assertThat(result.outputAt("wf@1/describe@1")).isEqualTo("list=[1, 2]");
  }

  @Test
  public void of_contentPort_getsTheUserMessage() {
    FunctionNode<Content, String> echo =
        FunctionNodes.of("echo", Content.class, String.class, (ctx, message) -> message.text());

    RunResult result = run(chain(echo));

    result.assertCompleted();
    assertThat(result.outputAt("wf@1/echo@1")).isEqualTo("go");
  }

  @Test
  public void of_bodyReturningARouteEvent_sendsItWithoutAnOutput() {
    FunctionNode<Content, Event> route =
        FunctionNodes.of(
            "route",
            Content.class,
            Event.class,
            (ctx, message) ->
                Event.builder()
                    .actions(
                        EventActions.builder()
                            .route(ImmutableList.of(new Route.Tag("some_route")))
                            .build())
                    .build());

    RunResult result = run(chain(route));

    result.assertCompleted();
    Event event = result.eventsAt("wf@1/route@1").stream().collect(onlyElement());
    assertThat(event.output()).isEmpty();
    assertThat(event.actions().route()).hasValue(ImmutableList.of(new Route.Tag("some_route")));
  }

  @Test
  public void of_bodyReturningAContentEvent_sendsTheMessageWithoutAnOutput() {
    FunctionNode<Content, Event> say =
        FunctionNodes.of(
            "say",
            Content.class,
            Event.class,
            (ctx, message) ->
                Event.builder().content(Content.fromParts(Part.fromText("some content"))).build());

    RunResult result = run(chain(say));

    result.assertCompleted();
    Event event = result.eventsAt("wf@1/say@1").stream().collect(onlyElement());
    assertThat(event.output()).isEmpty();
    assertThat(event.content().get().text()).isEqualTo("some content");
  }

  @Test
  public void of_bodySettingStateAndReturningNothing_sendsTheStateDelta() {
    FunctionNode<Content, Void> write =
        FunctionNodes.of(
            "write",
            Content.class,
            Void.class,
            (ctx, message) -> {
              ctx.state().put("my_key", "my_value");
              return null;
            });
    FunctionNode<Void, String> read =
        FunctionNodes.of(
            "read",
            Void.class,
            String.class,
            (ctx, ignored) -> "my_key=" + ctx.state().get("my_key"));

    RunResult result = run(chain(write, read));

    result.assertCompleted();
    Event written = result.eventsAt("wf@1/write@1").stream().collect(onlyElement());
    assertThat(written.actions().stateDelta()).containsExactly("my_key", "my_value");
    assertThat(written.output()).isEmpty();
    assertThat(result.outputAt("wf@1/read@1")).isEqualTo("my_key=my_value");
  }

  @Test
  public void of_bodySettingStateAndReturningAnEvent_mergesBothStateDeltas() {
    FunctionNode<Content, Event> write =
        FunctionNodes.of(
            "write",
            Content.class,
            Event.class,
            (ctx, message) -> {
              ctx.state().put("from_ctx", "ctx_value");
              return Event.builder()
                  .output("result")
                  .actions(
                      EventActions.builder()
                          .stateDelta(new HashMap<>(ImmutableMap.of("from_event", "event_value")))
                          .build())
                  .build();
            });

    RunResult result = run(chain(write));

    result.assertCompleted();
    Event written = result.eventsAt("wf@1/write@1").stream().collect(onlyElement());
    assertThat(written.output()).hasValue("result");
    assertThat(written.actions().stateDelta())
        .containsExactly("from_event", "event_value", "from_ctx", "ctx_value");
  }

  @Test
  public void of_inputThatDoesNotFitThePort_failsTheNodeWithoutQuotingTheValue() {
    // Arrange: an Object output has no schema, so the build leaves this edge to run time.
    FunctionNode<Content, Object> secret =
        FunctionNodes.of("secret", Content.class, Object.class, (ctx, message) -> "s3cr3t");
    FunctionNode<Order, String> describe =
        FunctionNodes.of("describe", Order.class, String.class, (ctx, order) -> order.id());

    RunResult result = run(chain(secret, describe));

    String message = result.errorMessage("NodeInputValidationException");
    assertThat(message).contains("input of node 'describe'");
    assertThat(message).doesNotContain("s3cr3t");
  }

  @Test
  public void of_valueThatIsNotAContent_failsAContentPortWithoutQuotingTheValue() {
    // Arrange: an Object output has no schema, so the build leaves this edge to run time.
    FunctionNode<Content, Object> secret =
        FunctionNodes.of("secret", Content.class, Object.class, (ctx, message) -> "s3cr3t");
    FunctionNode<Content, String> read =
        FunctionNodes.of("read", Content.class, String.class, (ctx, content) -> content.text());

    RunResult result = run(chain(secret, read));

    String message = result.errorMessage("NodeInputValidationException");
    assertThat(message).contains("input of node 'read'");
    assertThat(message).doesNotContain("s3cr3t");
  }

  @Test
  public void of_body_runsOnTheRunnersScheduler() {
    ExecutorService executor =
        Executors.newSingleThreadExecutor(task -> new Thread(task, "app-scheduler"));
    FunctionNode<Content, String> where =
        FunctionNodes.of(
            "where",
            Content.class,
            String.class,
            (ctx, message) -> Thread.currentThread().getName());

    RunResult result;
    try {
      result = run(chain(where), Schedulers.from(executor));
    } finally {
      executor.shutdownNow();
    }

    result.assertCompleted();
    assertThat(result.outputAt("wf@1/where@1")).isEqualTo("app-scheduler");
  }

  @Test
  public void singleThreadRunner_parallelBodiesThatWaitForEachOtherOnIo_complete() {
    // Each body blocks until both run, so they need a thread each, which the Runner's lacks.
    ExecutorService executor = Executors.newSingleThreadExecutor();
    CountDownLatch bothRunning = new CountDownLatch(2);
    List<Boolean> met = new CopyOnWriteArrayList<>();
    NodeBody<Content, Object> body =
        (ctx, message) -> {
          bothRunning.countDown();
          met.add(bothRunning.await(10, SECONDS));
          return null; // A parallel pair may not both output as terminal nodes.
        };
    FunctionNode<Content, Object> a =
        FunctionNodes.builder(Content.class, Object.class)
            .name("a")
            .scheduler(Schedulers.io())
            .body(body)
            .build();
    FunctionNode<Content, Object> b = a.toBuilder().name("b").build();
    Workflow workflow =
        Workflow.builder()
            .name("wf")
            .edges(new Edge(Start.INSTANCE, a), new Edge(Start.INSTANCE, b))
            .build();

    RunResult result;
    try {
      result = run(workflow, Schedulers.from(executor));
    } finally {
      executor.shutdownNow();
    }

    result.assertCompleted();
    assertThat(met).containsExactly(true, true);
  }

  @Test
  public void builderScheduler_body_runsOnThatScheduler() {
    ExecutorService nodeExecutor =
        Executors.newSingleThreadExecutor(task -> new Thread(task, "node-scheduler"));
    ExecutorService runnerExecutor =
        Executors.newSingleThreadExecutor(task -> new Thread(task, "app-scheduler"));
    FunctionNode<Content, String> where =
        FunctionNodes.builder(Content.class, String.class)
            .name("where")
            .scheduler(Schedulers.from(nodeExecutor))
            .body((ctx, message) -> Thread.currentThread().getName())
            .build();

    RunResult result;
    try {
      result = run(chain(where), Schedulers.from(runnerExecutor));
    } finally {
      nodeExecutor.shutdownNow();
      runnerExecutor.shutdownNow();
    }

    result.assertCompleted();
    assertThat(result.outputAt("wf@1/where@1")).isEqualTo("node-scheduler");
  }

  @Test
  public void builderScheduler_afterTheBody_successorAndCallerRunOnTheRunnersScheduler() {
    ExecutorService nodeExecutor =
        Executors.newSingleThreadExecutor(task -> new Thread(task, "node-scheduler"));
    ExecutorService appExecutor =
        Executors.newSingleThreadExecutor(task -> new Thread(task, "app-scheduler"));
    Map<String, String> threads = new ConcurrentHashMap<>();
    FunctionNode<Content, String> first =
        FunctionNodes.builder(Content.class, String.class)
            .name("first")
            .scheduler(Schedulers.from(nodeExecutor))
            .body((ctx, message) -> {
              threads.put("body", Thread.currentThread().getName());
              // Returns after the Runner's thread is idle, so a broken hand-back cannot hide.
              appExecutor.submit(() -> {}).get(10, SECONDS);
              return "out";
            })
            .build();
    Node second =
        dispatcher(
            "second",
            (ctx, input) ->
                Flowable.fromCallable(() -> {
                  threads.put("successor", Thread.currentThread().getName());
                  return "done";
                }));
    Runner runner = runner(chain(first, second), Schedulers.from(appExecutor));
    Session session = runner.sessionService().createSession(APP, USER).blockingGet();
    AtomicReference<Throwable> error = new AtomicReference<>();

    try {
      runner
          .runAsync(USER, session.id(), Content.fromParts(Part.fromText("go")))
          // The Runner's thread subscribes, so a quick first node cannot start "second" on main.
          .subscribeOn(Schedulers.from(appExecutor))
          .doOnNext(event -> {
            if (RunResult.pathOf(event).equals("wf@1/first@1") && event.output().isPresent()) {
              threads.put("onNext", Thread.currentThread().getName());
            }
          })
          .timeout(30, SECONDS)
          // Requests every event up front, so that no later request drains them on this thread.
          .ignoreElements()
          .blockingSubscribe(() -> {}, error::set);
    } finally {
      nodeExecutor.shutdownNow();
      appExecutor.shutdownNow();
    }

    assertThat(error.get()).isNull();
    assertThat(threads)
        .containsExactly(
            "body", "node-scheduler", "successor", "app-scheduler", "onNext", "app-scheduler");
  }

  @Test
  public void body_callerTraceContext_reachesTheBodyItsChildAndTheOutputsCallback() {
    ContextKey<String> key = ContextKey.named("caller");
    List<String> seen = new CopyOnWriteArrayList<>();
    ExecutorService nodeExecutor = Executors.newSingleThreadExecutor();
    Node child =
        dispatcher(
            "child",
            (ctx, input) ->
                Flowable.fromCallable(() -> {
                  seen.add("child: " + io.opentelemetry.context.Context.current().get(key));
                  return "done";
                }));
    FunctionNode<Content, Object> parent =
        FunctionNodes.builder(Content.class, Object.class)
            .name("parent")
            .rerunOnResume(true)
            // Adds the hop back to the Runner's scheduler, which must keep the context too.
            .scheduler(Schedulers.from(nodeExecutor))
            .body((ctx, message) -> {
              seen.add("body: " + io.opentelemetry.context.Context.current().get(key));
              return ctx.runNode(child).blockingGet();
            })
            .build();
    BasePlugin recorder =
        new BasePlugin("recorder") {
          @Override
          public Maybe<Event> onEventCallback(InvocationContext invocationContext, Event event) {
            if (RunResult.pathOf(event).equals("wf@1/parent@1") && event.output().isPresent()) {
              seen.add("output: " + io.opentelemetry.context.Context.current().get(key));
            }
            return Maybe.empty();
          }
        };

    try (Scope unused = io.opentelemetry.context.Context.current().with(key, "set").makeCurrent()) {
      ImmutableList<Event> unusedEvents =
          new WorkflowSession(chain(parent), /* resumable= */ false, recorder).turn(go());
    } finally {
      nodeExecutor.shutdownNow();
    }

    assertThat(seen).containsExactly("body: set", "child: set", "output: set").inOrder();
  }

  @Test
  public void runDisposed_sleepingBody_isInterrupted() throws InterruptedException {
    // Arrange: an executor scheduler, which does not interrupt on its own when disposed.
    CountDownLatch started = new CountDownLatch(1);
    CountDownLatch interrupted = new CountDownLatch(1);
    ExecutorService executor = Executors.newCachedThreadPool();
    FunctionNode<Content, String> sleeper =
        FunctionNodes.builder(Content.class, String.class)
            .name("sleeper")
            .scheduler(Schedulers.from(executor))
            .body((ctx, message) -> {
              started.countDown();
              try {
                Thread.sleep(60_000);
              } catch (InterruptedException e) {
                interrupted.countDown();
              }
              return "late";
            })
            .build();
    try {
      Runner runner = runner(chain(sleeper), /* scheduler= */ null);
      Session session = runner.sessionService().createSession(APP, USER).blockingGet();
      Disposable run =
          runner.runAsync(USER, session.id(), Content.fromParts(Part.fromText("go"))).subscribe();
      assertThat(started.await(10, SECONDS)).isTrue();

      run.dispose();

      assertThat(interrupted.await(10, SECONDS)).isTrue();
    } finally {
      executor.shutdownNow();
    }
  }

  @Test
  public void runDisposed_sleepingConfirmationPredicate_isInterruptedAndTheBodyDoesNotRun()
      throws InterruptedException {
    // Arrange: an executor scheduler, which does not interrupt on its own when disposed.
    CountDownLatch started = new CountDownLatch(1);
    CountDownLatch interrupted = new CountDownLatch(1);
    AtomicInteger runs = new AtomicInteger();
    ExecutorService executor = Executors.newCachedThreadPool();
    FunctionNode<Content, String> transfer =
        transfer(runs)
            .scheduler(Schedulers.from(executor))
            .requireConfirmation((ctx, message) -> {
              started.countDown();
              try {
                Thread.sleep(60_000);
              } catch (InterruptedException e) {
                interrupted.countDown();
                Thread.currentThread().interrupt();
              }
              return false;
            })
            .build();
    try {
      Runner runner = runner(chain(transfer), Schedulers.from(executor));
      Session session = runner.sessionService().createSession(APP, USER).blockingGet();
      Disposable run =
          runner.runAsync(USER, session.id(), Content.fromParts(Part.fromText("go"))).subscribe();
      assertThat(started.await(10, SECONDS)).isTrue();

      run.dispose();

      assertThat(interrupted.await(10, SECONDS)).isTrue();
      executor.shutdown();
      assertThat(executor.awaitTermination(10, SECONDS)).isTrue();
      assertThat(runs.get()).isEqualTo(0);
    } finally {
      executor.shutdownNow();
    }
  }

  @Test
  public void runDisposed_whileDecodingTheInput_doesNotStartTheConfirmationPredicate()
      throws InterruptedException {
    // Arrange: the cancel lands while the input decodes, before the predicate would start.
    SlowToDecode.decoding = new CountDownLatch(1);
    AtomicInteger predicateRuns = new AtomicInteger();
    AtomicInteger runs = new AtomicInteger();
    ExecutorService executor = Executors.newCachedThreadPool();
    FunctionNode<SlowToDecode, String> transfer =
        FunctionNodes.builder(SlowToDecode.class, String.class)
            .name("transfer")
            .scheduler(Schedulers.from(executor))
            .requireConfirmation((ctx, input) -> {
              predicateRuns.incrementAndGet();
              return false;
            })
            .body((ctx, input) -> {
              runs.incrementAndGet();
              return "sent";
            })
            .build();
    try {
      Runner runner =
          runner(
              chain(emitter("make", ImmutableMap.of("id", "a1")), transfer),
              Schedulers.from(executor));
      Session session = runner.sessionService().createSession(APP, USER).blockingGet();
      Disposable run =
          runner.runAsync(USER, session.id(), Content.fromParts(Part.fromText("go"))).subscribe();
      assertThat(SlowToDecode.decoding.await(10, SECONDS)).isTrue();

      run.dispose();

      executor.shutdown();
      assertThat(executor.awaitTermination(10, SECONDS)).isTrue();
      assertThat(predicateRuns.get()).isEqualTo(0);
      assertThat(runs.get()).isEqualTo(0);
    } finally {
      executor.shutdownNow();
    }
  }

  @Test
  public void runDisposed_bodyThatKeepsTheInterrupt_leavesTheThreadUninterruptedForTheNextTask()
      throws Exception {
    // Arrange: one thread runs every task and keeps an interrupt between them, unlike a pool.
    BlockingQueue<Runnable> tasks = new LinkedBlockingQueue<>();
    AtomicBoolean stopped = new AtomicBoolean();
    Thread worker =
        new Thread(() -> {
          while (!stopped.get()) {
            Uninterruptibles.takeUninterruptibly(tasks).run();
          }
        });
    worker.setDaemon(true);
    worker.start();
    CountDownLatch started = new CountDownLatch(1);
    CountDownLatch finished = new CountDownLatch(1);
    AtomicBoolean sawInterrupt = new AtomicBoolean();
    FunctionNode<Content, String> spinner =
        FunctionNodes.builder(Content.class, String.class)
            .name("spinner")
            .scheduler(Schedulers.from(tasks::add))
            .body((ctx, message) -> {
              started.countDown();
              long deadline = System.nanoTime() + SECONDS.toNanos(10);
              while (!Thread.currentThread().isInterrupted() && System.nanoTime() < deadline) {
                Thread.onSpinWait();
              }
              sawInterrupt.set(Thread.currentThread().isInterrupted());
              finished.countDown();
              return "late";
            })
            .build();
    try {
      Runner runner = runner(chain(spinner), Schedulers.from(tasks::add));
      Session session = runner.sessionService().createSession(APP, USER).blockingGet();
      Disposable run =
          runner.runAsync(USER, session.id(), Content.fromParts(Part.fromText("go"))).subscribe();
      assertThat(started.await(10, SECONDS)).isTrue();

      run.dispose();
      assertThat(finished.await(10, SECONDS)).isTrue();
      CompletableFuture<Boolean> nextTaskInterrupted = new CompletableFuture<>();
      tasks.add(() -> nextTaskInterrupted.complete(Thread.currentThread().isInterrupted()));

      assertThat(sawInterrupt.get()).isTrue();
      assertThat(nextTaskInterrupted.get(10, SECONDS)).isFalse();
    } finally {
      stopped.set(true);
      tasks.add(() -> {});
    }
  }

  @Test
  public void inlineScheduler_runDisposedFromAnotherThread_interruptsTheBodyAndClearsTheInterrupt()
      throws Exception {
    // Arrange: a trampoline scheduler runs the body on the caller's thread, which subscribes.
    CountDownLatch started = new CountDownLatch(1);
    AtomicBoolean sawInterrupt = new AtomicBoolean();
    FunctionNode<Content, String> sleeper =
        FunctionNodes.builder(Content.class, String.class)
            .name("sleeper")
            .scheduler(Schedulers.trampoline())
            .body((ctx, message) -> {
              started.countDown();
              try {
                Thread.sleep(60_000);
              } catch (InterruptedException e) {
                sawInterrupt.set(true);
                Thread.currentThread().interrupt();
              }
              return "late";
            })
            .build();
    TestSubscriber<Event> subscriber = new TestSubscriber<>();
    ExecutorService caller = Executors.newSingleThreadExecutor();
    try {
      Future<Boolean> callerInterrupted =
          runInline(caller, chain(sleeper), /* interruptFirst= */ false, subscriber);
      assertThat(started.await(10, SECONDS)).isTrue();

      subscriber.cancel();

      assertThat(callerInterrupted.get(10, SECONDS)).isFalse();
      assertThat(sawInterrupt.get()).isTrue();
    } finally {
      caller.shutdownNow();
    }
  }

  @Test
  public void inlineScheduler_callerAlreadyInterrupted_keepsTheInterruptAfterTheBodyReturns()
      throws Exception {
    // Arrange: a trampoline scheduler runs the body on the caller's thread, interrupted beforehand.
    AtomicBoolean bodySawInterrupt = new AtomicBoolean();
    FunctionNode<Content, String> quick =
        FunctionNodes.builder(Content.class, String.class)
            .name("quick")
            .scheduler(Schedulers.trampoline())
            .body((ctx, message) -> {
              bodySawInterrupt.set(Thread.currentThread().isInterrupted());
              return "done";
            })
            .build();
    TestSubscriber<Event> subscriber = new TestSubscriber<>();
    ExecutorService caller = Executors.newSingleThreadExecutor();
    try {
      Future<Boolean> callerInterrupted =
          runInline(caller, chain(quick), /* interruptFirst= */ true, subscriber);

      assertThat(callerInterrupted.get(10, SECONDS)).isTrue();
    } finally {
      caller.shutdownNow();
    }

    subscriber.assertComplete().assertNoErrors();
    assertThat(bodySawInterrupt.get()).isTrue();
  }

  @Test
  public void inlineScheduler_callerInterruptedThenRunDisposed_keepsTheCallersInterrupt()
      throws Exception {
    // Arrange: the caller's interrupt and the cancel's both reach the body on the caller's thread.
    CountDownLatch started = new CountDownLatch(1);
    CountDownLatch canceled = new CountDownLatch(1);
    AtomicBoolean sawCancel = new AtomicBoolean();
    AtomicBoolean cancelInterruptedTheBody = new AtomicBoolean();
    FunctionNode<Content, String> waiter =
        FunctionNodes.builder(Content.class, String.class)
            .name("waiter")
            .scheduler(Schedulers.trampoline())
            .body((ctx, message) -> {
              boolean callerInterrupt = Thread.interrupted();
              started.countDown();
              sawCancel.set(Uninterruptibles.awaitUninterruptibly(canceled, 10, SECONDS));
              cancelInterruptedTheBody.set(Thread.currentThread().isInterrupted());
              if (callerInterrupt) {
                Thread.currentThread().interrupt();
              }
              return "late";
            })
            .build();
    TestSubscriber<Event> subscriber = new TestSubscriber<>();
    ExecutorService caller = Executors.newSingleThreadExecutor();
    try {
      Future<Boolean> callerInterrupted =
          runInline(caller, chain(waiter), /* interruptFirst= */ true, subscriber);
      assertThat(started.await(10, SECONDS)).isTrue();

      subscriber.cancel();
      canceled.countDown();

      assertThat(callerInterrupted.get(10, SECONDS)).isTrue();
      assertThat(sawCancel.get()).isTrue();
      assertThat(cancelInterruptedTheBody.get()).isTrue();
    } finally {
      caller.shutdownNow();
    }
  }

  @Test
  public void inlineScheduler_bodyInterruptsItself_callerSeesTheInterrupt() throws Exception {
    // Arrange: nothing cancels the node, so only the body interrupts the caller's thread.
    FunctionNode<Content, String> restorer =
        FunctionNodes.builder(Content.class, String.class)
            .name("restorer")
            .scheduler(Schedulers.trampoline())
            .body((ctx, message) -> {
              Thread.currentThread().interrupt();
              return "done";
            })
            .build();
    TestSubscriber<Event> subscriber = new TestSubscriber<>();
    ExecutorService caller = Executors.newSingleThreadExecutor();
    try {
      Future<Boolean> callerInterrupted =
          runInline(caller, chain(restorer), /* interruptFirst= */ false, subscriber);

      assertThat(callerInterrupted.get(10, SECONDS)).isTrue();
    } finally {
      caller.shutdownNow();
    }

    subscriber.assertComplete().assertNoErrors();
  }

  @Test
  public void inlineRunnerScheduler_bodyOnItsOwnScheduler_sendsTheOutputFromTheBodysThread() {
    // Arrange: an inline Runner scheduler has no thread to hand the outcome back to.
    AtomicReference<Thread> bodyThread = new AtomicReference<>();
    FunctionNode<Content, String> worker =
        FunctionNodes.builder(Content.class, String.class)
            .name("worker")
            .scheduler(Schedulers.io())
            .body((ctx, message) -> {
              bodyThread.set(Thread.currentThread());
              return "done";
            })
            .build();
    Runner runner = runner(chain(worker), Schedulers.trampoline());
    Session session = runner.sessionService().createSession(APP, USER).blockingGet();

    Thread outputThread =
        runner
            .runAsync(USER, session.id(), Content.fromParts(Part.fromText("go")))
            .filter(event -> RunResult.pathOf(event).equals("wf@1/worker@1"))
            .map(unused -> Thread.currentThread())
            .timeout(30, SECONDS)
            .blockingFirst();

    assertThat(outputThread).isSameInstanceAs(bodyThread.get());
  }

  @Test
  public void inlineScheduler_bodyReturns_leavesTheCallerUninterrupted() throws Exception {
    // Arrange: RxJava calls the node's cancellable after the body's result is sent.
    FunctionNode<Content, String> quick =
        FunctionNodes.builder(Content.class, String.class)
            .name("quick")
            .scheduler(Schedulers.trampoline())
            .body((ctx, message) -> "done")
            .build();
    TestSubscriber<Event> subscriber = new TestSubscriber<>();
    ExecutorService caller = Executors.newSingleThreadExecutor();
    try {
      Future<Boolean> callerInterrupted =
          runInline(caller, chain(quick), /* interruptFirst= */ false, subscriber);

      assertThat(callerInterrupted.get(10, SECONDS)).isFalse();
    } finally {
      caller.shutdownNow();
    }

    subscriber.assertComplete().assertNoErrors();
  }

  @Test
  public void inlineScheduler_failingBodyWithRetry_retriesOnTheCallersThread() throws Exception {
    // A failed attempt waits for its bodies, which must not move the retry off the caller's thread.
    List<String> threads = new CopyOnWriteArrayList<>();
    AtomicInteger runs = new AtomicInteger();
    FunctionNode<Content, String> flaky =
        FunctionNodes.builder(Content.class, String.class)
            .name("flaky")
            .config(retrying(2))
            .body((ctx, message) -> {
              threads.add(Thread.currentThread().getName());
              if (runs.incrementAndGet() == 1) {
                throw new IllegalStateException("first run fails");
              }
              return "retried";
            })
            .build();
    TestSubscriber<Event> subscriber = new TestSubscriber<>();
    ExecutorService caller = Executors.newSingleThreadExecutor(task -> new Thread(task, "caller"));

    try {
      Future<Boolean> callerInterrupted =
          runInline(caller, chain(flaky), /* interruptFirst= */ false, subscriber);
      assertThat(callerInterrupted.get(10, SECONDS)).isFalse();
      assertThat(subscriber.await(10, SECONDS)).isTrue();
    } finally {
      caller.shutdownNow();
    }

    assertThat(threads).containsExactly("caller", "caller");
    subscriber.assertComplete().assertNoErrors();
  }

  @Test
  public void inlineScheduler_bodyLeavesAChildRunning_nextNodeRunsOnTheCallersThread()
      throws Exception {
    // The child stops as soon as the attempt's end cancels it, so the run needs no other thread.
    List<String> threads = new CopyOnWriteArrayList<>();
    BaseTool pending =
        new BaseTool("pending", "Never answers.") {
          @Override
          public Single<Map<String, Object>> runAsync(
              Map<String, Object> args, ToolContext toolContext) {
            return Single.never();
          }
        };
    Node tool = ToolNodes.asNode(pending, "tool");
    FunctionNode<Content, String> starter =
        FunctionNodes.builder(Content.class, String.class)
            .name("starter")
            .rerunOnResume(true)
            .body((ctx, message) -> {
              Disposable unused =
                  ctx.runNode(tool, ImmutableMap.of()).subscribe(output -> {}, error -> {});
              return "started";
            })
            .build();
    FunctionNode<Object, String> next =
        FunctionNodes.of(
            "next",
            Object.class,
            String.class,
            (ctx, in) -> {
              threads.add(Thread.currentThread().getName());
              return "next out";
            });
    TestSubscriber<Event> subscriber = new TestSubscriber<>();
    ExecutorService caller = Executors.newSingleThreadExecutor(task -> new Thread(task, "caller"));

    try {
      Future<Boolean> callerInterrupted =
          runInline(caller, chain(starter, next), /* interruptFirst= */ false, subscriber);
      assertThat(callerInterrupted.get(10, SECONDS)).isFalse();
      assertThat(subscriber.await(10, SECONDS)).isTrue();
    } finally {
      caller.shutdownNow();
    }

    assertThat(threads).containsExactly("caller");
    subscriber.assertComplete().assertNoErrors();
  }

  @Test
  public void inlineScheduler_toolThatThrowsWithRetry_retriesOnTheCallersThread() throws Exception {
    // The failure leaves the tool call once it has returned, so the retry needs no other thread.
    List<String> threads = new CopyOnWriteArrayList<>();
    BaseTool flaky =
        new BaseTool("flaky", "Throws on its first call.") {
          @Override
          public Single<Map<String, Object>> runAsync(
              Map<String, Object> args, ToolContext toolContext) {
            threads.add(Thread.currentThread().getName());
            if (threads.size() == 1) {
              throw new IllegalStateException("first call throws");
            }
            return Single.just(ImmutableMap.of("result", "retried"));
          }
        };
    Node tool = ToolNodes.asNode(flaky, "tool", retrying(2));
    TestSubscriber<Event> subscriber = new TestSubscriber<>();
    ExecutorService caller = Executors.newSingleThreadExecutor(task -> new Thread(task, "caller"));

    try {
      Future<Boolean> callerInterrupted =
          runInline(
              caller,
              chain(emitter("args", ImmutableMap.of()), tool),
              /* interruptFirst= */ false,
              subscriber);
      assertThat(callerInterrupted.get(10, SECONDS)).isFalse();
      assertThat(subscriber.await(10, SECONDS)).isTrue();
    } finally {
      caller.shutdownNow();
    }

    assertThat(threads).containsExactly("caller", "caller");
    subscriber.assertComplete().assertNoErrors();
  }

  @Test
  public void nodeTimeout_sleepingBody_isInterruptedAndFailsWithNodeTimeoutException()
      throws InterruptedException {
    CountDownLatch interrupted = new CountDownLatch(1);
    FunctionNode<Content, String> sleeper =
        FunctionNodes.builder(Content.class, String.class)
            .name("sleeper")
            .config(NodeConfig.builder().timeout(Duration.ofSeconds(1)).build())
            .body((ctx, message) -> {
              try {
                Thread.sleep(60_000);
              } catch (InterruptedException e) {
                interrupted.countDown();
              }
              return "late";
            })
            .build();

    RunResult result = run(chain(sleeper));

    assertThat(interrupted.await(10, SECONDS)).isTrue();
    assertThat(result.error()).isInstanceOf(NodeTimeoutException.class);
    assertThat(result.errorMessage("NodeTimeoutException")).contains("'sleeper'");
  }

  @Test
  public void nodeTimeout_bodyIgnoringTheInterrupt_runFailsOnlyAfterItReturns() throws Exception {
    // The body waits for the run to end, at most 2 s, so a run that ends first records it first.
    List<String> timeline = Collections.synchronizedList(new ArrayList<>());
    CountDownLatch runEnded = new CountDownLatch(1);
    CountDownLatch bodyReturned = new CountDownLatch(1);
    AtomicBoolean interrupted = new AtomicBoolean();
    FunctionNode<Content, String> stubborn =
        FunctionNodes.builder(Content.class, String.class)
            .name("stubborn")
            .config(NodeConfig.builder().timeout(Duration.ofMillis(200)).build())
            .body((ctx, message) -> {
              var unused = Uninterruptibles.awaitUninterruptibly(runEnded, 2, SECONDS);
              interrupted.set(Thread.currentThread().isInterrupted());
              timeline.add("body returned");
              bodyReturned.countDown();
              return "late";
            })
            .build();
    ExecutorService executor = Executors.newCachedThreadPool();

    RunResult result;
    try {
      result = run(chain(stubborn), Schedulers.from(executor));
      timeline.add("run ended");
      runEnded.countDown();
      assertThat(bodyReturned.await(10, SECONDS)).isTrue();
    } finally {
      executor.shutdownNow();
    }

    assertThat(timeline).containsExactly("body returned", "run ended").inOrder();
    assertThat(interrupted.get()).isTrue();
    assertThat(result.errorMessage("NodeTimeoutException")).contains("'stubborn'");
  }

  @Test
  public void nodeTimeoutWithRetry_bodyIgnoringTheInterrupt_retryStartsOnlyAfterItReturns()
      throws Exception {
    // Attempt 1 waits for attempt 2, at most 2 s, so an overlapping retry records its start first.
    AtomicInteger attempts = new AtomicInteger();
    List<String> timeline = Collections.synchronizedList(new ArrayList<>());
    CountDownLatch retryStarted = new CountDownLatch(1);
    CountDownLatch firstReturned = new CountDownLatch(1);
    AtomicBoolean firstInterrupted = new AtomicBoolean();
    FunctionNode<Content, String> stubborn =
        FunctionNodes.builder(Content.class, String.class)
            .name("stubborn")
            .config(
                NodeConfig.builder()
                    .timeout(Duration.ofMillis(200))
                    .retryConfig(
                        RetryConfig.builder()
                            .maxAttempts(2)
                            .initialDelay(Duration.ZERO)
                            .jitter(0)
                            .build())
                    .build())
            .body((ctx, message) -> {
              int attempt = attempts.incrementAndGet();
              timeline.add("start " + attempt);
              if (attempt == 1) {
                var unused = Uninterruptibles.awaitUninterruptibly(retryStarted, 2, SECONDS);
                firstInterrupted.set(Thread.currentThread().isInterrupted());
                timeline.add("end 1");
                firstReturned.countDown();
                return "late";
              }
              retryStarted.countDown();
              return "retried";
            })
            .build();
    ExecutorService executor = Executors.newCachedThreadPool();

    RunResult result;
    try {
      result = run(chain(stubborn), Schedulers.from(executor));
      assertThat(firstReturned.await(10, SECONDS)).isTrue();
    } finally {
      executor.shutdownNow();
    }

    assertThat(timeline).containsExactly("start 1", "end 1", "start 2").inOrder();
    assertThat(firstInterrupted.get()).isTrue();
    result.assertCompleted();
    assertThat(result.outputAt("wf@1/stubborn@1")).isEqualTo("retried");
  }

  @Test
  public void nodeTimeoutWithRetry_bodyTriesToRunAnotherNodeUnderItsContext_retryWaitsForTheBody()
      throws Exception {
    // "outer" tries to run "inner" under its own context, which fails, then outlives its timeout.
    AtomicInteger attempts = new AtomicInteger();
    List<String> timeline = Collections.synchronizedList(new ArrayList<>());
    CountDownLatch retryStarted = new CountDownLatch(1);
    CountDownLatch firstReturned = new CountDownLatch(1);
    FunctionNode<Object, String> inner =
        FunctionNodes.of("inner", Object.class, String.class, (ctx, in) -> "inner out");
    FunctionNode<Content, String> outer =
        FunctionNodes.builder(Content.class, String.class)
            .name("outer")
            .config(
                NodeConfig.builder()
                    .timeout(Duration.ofMillis(200))
                    .retryConfig(
                        RetryConfig.builder()
                            .maxAttempts(2)
                            .initialDelay(Duration.ZERO)
                            .jitter(0)
                            .build())
                    .build())
            .body((ctx, message) -> {
              int attempt = attempts.incrementAndGet();
              timeline.add("start " + attempt);
              if (attempt == 1) {
                Completable innerRun = inner.runNode(ctx, null).ignoreElements();
                assertThrows(IllegalStateException.class, innerRun::blockingAwait);
                timeline.add("inner refused");
                var unused = Uninterruptibles.awaitUninterruptibly(retryStarted, 2, SECONDS);
                timeline.add("end 1");
                firstReturned.countDown();
                return "late";
              }
              retryStarted.countDown();
              return "retried";
            })
            .build();
    ExecutorService executor = Executors.newCachedThreadPool();

    RunResult result;
    try {
      result = run(chain(outer), Schedulers.from(executor));
      assertThat(firstReturned.await(10, SECONDS)).isTrue();
    } finally {
      executor.shutdownNow();
    }

    assertThat(timeline).containsExactly("start 1", "inner refused", "end 1", "start 2").inOrder();
    result.assertCompleted();
    assertThat(result.outputAt("wf@1/outer@1")).isEqualTo("retried");
  }

  @Test
  public void nodeTimeoutWithRetry_bodyRunsAChildAfterTheInterrupt_childNeverStarts()
      throws Exception {
    // The first run ignores the interrupt, then runs a child as if it had not been canceled.
    List<String> timeline = new CopyOnWriteArrayList<>();
    AtomicInteger runs = new AtomicInteger();
    FunctionNode<Object, String> child =
        FunctionNodes.of(
            "child",
            Object.class,
            String.class,
            (ctx, in) -> {
              timeline.add("child " + in);
              return "out " + in;
            });
    FunctionNode<Content, Object> caller =
        FunctionNodes.builder(Content.class, Object.class)
            .name("caller")
            .rerunOnResume(true)
            .config(
                NodeConfig.builder()
                    .timeout(Duration.ofMillis(300))
                    .retryConfig(instantRetry(2))
                    .build())
            .body((ctx, message) -> {
              if (runs.incrementAndGet() > 1) {
                return ctx.runNode(child, "retry").blockingGet();
              }
              Object unused = ctx.runNode(child, "before").blockingGet();
              Uninterruptibles.sleepUninterruptibly(Duration.ofMillis(600));
              timeline.add("interrupted " + Thread.interrupted());
              try {
                unused = ctx.runNode(child, "after").blockingGet();
              } catch (CancellationException e) {
                timeline.add("rejected");
              }
              return "late";
            })
            .build();

    RunResult result = runOnFreshThreads(chain(caller));

    assertThat(timeline)
        .containsExactly("child before", "interrupted true", "rejected", "child retry")
        .inOrder();
    result.assertCompleted();
    // The rejected call took no run ID, so the retry's child is the second.
    assertThat(result.outputAt("wf@1/caller@1/child@2")).isEqualTo("out retry");
  }

  @Test
  public void nodeTimeoutWithRetry_bodyRunsAChildAsTheInterruptWakesIt_takesNoRunId()
      throws Exception {
    // Without the rejection before the interrupt, the late call often takes child@1 from the retry.
    for (int round = 1; round <= 5; round++) {
      List<Object> lateCalls = new CopyOnWriteArrayList<>();
      AtomicInteger attempts = new AtomicInteger();
      FunctionNode<Object, String> child =
          FunctionNodes.of("child", Object.class, String.class, (ctx, in) -> "out " + in);
      FunctionNode<Content, Object> caller =
          FunctionNodes.builder(Content.class, Object.class)
              .name("caller")
              .rerunOnResume(true)
              .config(
                  NodeConfig.builder()
                      .timeout(Duration.ofMillis(200))
                      .retryConfig(instantRetry(2))
                      .build())
              .body((ctx, message) -> {
                if (attempts.incrementAndGet() > 1) {
                  return ctx.runNode(child, "retry").blockingGet();
                }
                try {
                  Thread.sleep(10_000);
                } catch (InterruptedException e) {
                  try {
                    lateCalls.add(ctx.runNode(child, "late").blockingGet());
                  } catch (CancellationException rejected) {
                    lateCalls.add(rejected);
                  }
                }
                return "late";
              })
              .build();

      RunResult result = runOnFreshThreads(chain(caller));

      result.assertCompleted();
      assertThat(lateCalls).hasSize(1);
      assertThat(lateCalls.get(0)).isInstanceOf(CancellationException.class);
      assertThat(result.outputAt("wf@1/caller@1/child@1")).isEqualTo("out retry");
    }
  }

  @Test
  public void nodeTimeoutWithRetry_runNodeCallPassingTheCheckAsTheAttemptEnds_takesNoRunId()
      throws Exception {
    // The child's first name() call, which startChild makes before it takes a run ID, waits for
    // the caller's timeout. The cancel closes the caller's scope before it interrupts the body, so
    // the call returns after the attempt ended.
    AtomicBoolean slowName = new AtomicBoolean(true);
    Node child =
        new Node() {
          @Override
          public String name() {
            if (slowName.getAndSet(false)) {
              try {
                Thread.sleep(10_000);
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
            }
            return "child";
          }

          @Override
          public Flowable<?> runNode(Context context, @Nullable Object nodeInput) {
            return Flowable.just("out " + nodeInput);
          }
        };
    List<Object> lateCalls = new CopyOnWriteArrayList<>();
    AtomicInteger attempts = new AtomicInteger();
    FunctionNode<Content, Object> caller =
        FunctionNodes.builder(Content.class, Object.class)
            .name("caller")
            .rerunOnResume(true)
            .config(
                NodeConfig.builder()
                    .timeout(Duration.ofMillis(200))
                    .retryConfig(instantRetry(2))
                    .build())
            .body((ctx, message) -> {
              if (attempts.incrementAndGet() > 1) {
                return ctx.runNode(child, "retry").blockingGet();
              }
              try {
                lateCalls.add(ctx.runNode(child, "late").blockingGet());
              } catch (CancellationException rejected) {
                lateCalls.add(rejected);
              }
              return "late";
            })
            .build();

    RunResult result = runOnFreshThreads(chain(caller));

    result.assertCompleted();
    assertThat(lateCalls).hasSize(1);
    assertThat(lateCalls.get(0)).isInstanceOf(CancellationException.class);
    assertThat(result.outputAt("wf@1/caller@1/child@1")).isEqualTo("out retry");
  }

  @Test
  public void runNodeWithARunIdAfterTheAttemptEnded_failsInsteadOfJoiningTheFinishedRun()
      throws Exception {
    FunctionNode<Object, String> child =
        FunctionNodes.of("child", Object.class, String.class, (ctx, in) -> "child out");
    RunNodeConfig runIdX = RunNodeConfig.builder().runId("x").build();
    CountDownLatch callerFinished = new CountDownLatch(1);
    CountDownLatch lateCallDone = new CountDownLatch(1);
    AtomicReference<Object> lateCall = new AtomicReference<>();
    FunctionNode<Content, String> caller =
        FunctionNodes.builder(Content.class, String.class)
            .name("caller")
            .rerunOnResume(true)
            .body((ctx, message) -> {
              var unused = ctx.runNode(child, null, runIdX).blockingGet();
              new Thread(
                      () -> {
                        try {
                          if (!Uninterruptibles.awaitUninterruptibly(callerFinished, 5, SECONDS)) {
                            throw new IllegalStateException("The caller did not finish.");
                          }
                          lateCall.set(ctx.runNode(child, null, runIdX).blockingGet());
                        } catch (RuntimeException e) {
                          lateCall.set(e);
                        }
                        lateCallDone.countDown();
                      })
                  .start();
              return "done";
            })
            .build();
    FunctionNode<Object, String> next =
        FunctionNodes.of(
            "next",
            Object.class,
            String.class,
            (ctx, in) -> {
              callerFinished.countDown();
              assertThat(lateCallDone.await(5, SECONDS)).isTrue();
              return "next out";
            });

    RunResult result = runOnFreshThreads(chain(caller, next));

    result.assertCompleted();
    assertThat(lateCall.get()).isInstanceOf(CancellationException.class);
  }

  @Test
  public void nodeTimeout_bodyStartingChildrenInALoop_reportsNoUndeliverableError() {
    FunctionNode<Object, String> child =
        FunctionNodes.of("child", Object.class, String.class, (ctx, in) -> "out");
    List<Edge> edges = new ArrayList<>();
    for (int i = 0; i < 8; i++) {
      FunctionNode<Content, Object> looper =
          FunctionNodes.builder(Content.class, Object.class)
              .name("looper" + i)
              .rerunOnResume(true)
              .config(NodeConfig.builder().timeout(Duration.ofMillis(3)).build())
              .body((ctx, message) -> {
                // Ends when a cancel interrupts a call or rejects the next one.
                for (int call = 0; call < 100_000; call++) {
                  var unused = ctx.runNode(child, null).blockingGet();
                }
                return "done";
              })
              .build();
      edges.add(new Edge(Start.INSTANCE, looper));
    }
    Workflow parent = Workflow.builder().name("wf").edges(edges.toArray(new Edge[0])).build();
    List<Throwable> undeliverable = new CopyOnWriteArrayList<>();
    var previousErrorHandler = RxJavaPlugins.getErrorHandler();
    RxJavaPlugins.setErrorHandler(undeliverable::add);

    try {
      // A cancel lands as a child's attempt starts only in some rounds, so repeat it.
      for (int round = 0; round < 200; round++) {
        RunResult result = run(parent);

        assertThat(result.error()).isInstanceOf(NodeTimeoutException.class);
      }
    } finally {
      RxJavaPlugins.setErrorHandler(previousErrorHandler);
    }

    assertThat(undeliverable).isEmpty();
  }

  @Test
  public void nodeTimeout_bodyAwaitingAChildBlockedInAModelCall_reportsNoUndeliverableError() {
    // Like Gemini's call without streaming, the model blocks the subscribing thread, the body's.
    TestLlm model = new TestLlm(() -> Flowable.fromFuture(new CompletableFuture<LlmResponse>()));
    LlmAgent child =
        LlmAgent.builder().name("child").model(model).mode(AgentMode.SINGLE_TURN).build();
    FunctionNode<Content, Object> caller =
        FunctionNodes.builder(Content.class, Object.class)
            .name("caller")
            .rerunOnResume(true)
            .config(NodeConfig.builder().timeout(Duration.ofMillis(50)).build())
            .body((ctx, message) -> ctx.runNode(child, "go").blockingGet())
            .build();
    List<Throwable> undeliverable = new CopyOnWriteArrayList<>();
    var previousErrorHandler = RxJavaPlugins.getErrorHandler();
    RxJavaPlugins.setErrorHandler(undeliverable::add);

    try {
      // The interrupt could reach the model call before its cancel only in some rounds.
      for (int round = 0; round < 30; round++) {
        RunResult result = run(chain(caller));

        assertThat(result.error()).isInstanceOf(NodeTimeoutException.class);
      }
    } finally {
      RxJavaPlugins.setErrorHandler(previousErrorHandler);
    }

    assertThat(undeliverable).isEmpty();
  }

  @Test
  public void nodeTimeout_childTheBodyLeftRunningOutlastsIt_failsTheNodeAfterItsOutput()
      throws Exception {
    // The child's tool blocks as it is subscribed and ignores the cancel, for up to 1 s.
    StubbornTool target = new StubbornTool();
    Node tool = ToolNodes.asNode(FunctionTool.create(target, "call"), "tool");
    FunctionNode<Content, String> caller =
        FunctionNodes.builder(Content.class, String.class)
            .name("caller")
            .rerunOnResume(true)
            .config(NodeConfig.builder().timeout(Duration.ofMillis(200)).build())
            .body((ctx, message) -> {
              var unused =
                  ctx.runNode(tool, ImmutableMap.of())
                      .subscribeOn(Schedulers.io())
                      .onErrorComplete()
                      .subscribe();
              target.body.firstStarted.await();
              return "done";
            })
            .build();

    RunResult result = runOnFreshThreads(chain(caller), target.body.firstReturned);

    assertThat(result.outputAt("wf@1/caller@1")).isEqualTo("done");
    assertThat(result.error()).isInstanceOf(NodeTimeoutException.class);
  }

  @Test
  public void failureWithRetry_childAwaitedThroughAFuture_isCanceledWithTheAttempt()
      throws Exception {
    // get(timeout) gives up on "inner" but leaves it running into the retry, which waits for it.
    List<String> timeline = new CopyOnWriteArrayList<>();
    CountDownLatch firstStarted = new CountDownLatch(1);
    CountDownLatch secondStarted = new CountDownLatch(1);
    CountDownLatch firstEnded = new CountDownLatch(1);
    AtomicInteger attempts = new AtomicInteger();
    Workflow inner =
        firstThenSecond(Duration.ofMillis(500), timeline, firstStarted, firstEnded, secondStarted);
    FunctionNode<Content, Object> caller =
        FunctionNodes.builder(Content.class, Object.class)
            .name("caller")
            .rerunOnResume(true)
            .config(retrying(2))
            .body((ctx, message) -> {
              if (attempts.incrementAndGet() == 1) {
                Future<Object> innerOutput = ctx.runNode(inner, null).toFuture();
                firstStarted.await();
                return innerOutput.get(300, MILLISECONDS);
              }
              var unused = secondStarted.await(400, MILLISECONDS);
              return "retried";
            })
            .build();

    RunResult result = runOnFreshThreads(chain(caller), firstEnded);

    assertThat(timeline).containsExactly("first end");
    result.assertCompleted();
    assertThat(result.outputAt("wf@1/caller@1")).isEqualTo("retried");
  }

  @Test
  public void siblingFailure_callerWaitingOnAChild_isReleasedAndRunsNoMoreChildren()
      throws Exception {
    // Canceled by its sibling's failure, "caller" ignores the interrupt, then runs another child.
    List<String> timeline = new CopyOnWriteArrayList<>();
    CountDownLatch slowStarted = new CountDownLatch(1);
    CountDownLatch slowEnded = new CountDownLatch(1);
    FunctionNode<Object, String> slow =
        FunctionNodes.of(
            "slow",
            Object.class,
            String.class,
            (ctx, in) -> {
              slowStarted.countDown();
              Uninterruptibles.sleepUninterruptibly(Duration.ofMillis(600));
              timeline.add("slow end");
              slowEnded.countDown();
              return "slow out";
            });
    FunctionNode<Object, String> child =
        FunctionNodes.of(
            "child",
            Object.class,
            String.class,
            (ctx, in) -> {
              timeline.add("child");
              return "child out";
            });
    FunctionNode<Object, String> caller =
        FunctionNodes.builder(Object.class, String.class)
            .name("caller")
            .rerunOnResume(true)
            .body((ctx, in) -> {
              try {
                Uninterruptibles.getUninterruptibly(ctx.runNode(slow, null).toFuture());
              } catch (ExecutionException e) {
                timeline.add("released by " + e.getCause().getClass().getSimpleName());
              }
              try {
                Object unusedOutput = ctx.runNode(child, null).blockingGet();
              } catch (CancellationException e) {
                timeline.add("rejected");
              }
              return "late";
            })
            .build();
    FunctionNode<Object, Void> failing =
        FunctionNodes.of(
            "failing",
            Object.class,
            Void.class,
            (ctx, in) -> {
              slowStarted.await();
              throw new IllegalStateException("fails");
            });
    Workflow parent =
        Workflow.builder()
            .name("wf")
            .edges(new Edge(Start.INSTANCE, caller), new Edge(Start.INSTANCE, failing))
            .build();

    List<Throwable> undeliverable = new CopyOnWriteArrayList<>();
    var previousErrorHandler = RxJavaPlugins.getErrorHandler();
    RxJavaPlugins.setErrorHandler(undeliverable::add);

    RunResult result;
    try {
      result = runOnFreshThreads(parent, slowEnded);
    } finally {
      RxJavaPlugins.setErrorHandler(previousErrorHandler);
    }

    assertThat(timeline)
        .containsExactly("released by CancellationException", "rejected", "slow end")
        .inOrder();
    assertThat(result.error()).isInstanceOf(IllegalStateException.class);
    assertThat(undeliverable).isEmpty();
  }

  @Test
  public void siblingFailure_callerBlockedOnAChild_reportsNoUndeliverableError() throws Exception {
    // The interrupt makes blockingGet dispose its call just as the cancel fails the child run.
    List<Throwable> undeliverable = new CopyOnWriteArrayList<>();
    var previousErrorHandler = RxJavaPlugins.getErrorHandler();
    RxJavaPlugins.setErrorHandler(undeliverable::add);
    try {
      for (int round = 0; round < 15; round++) {
        CountDownLatch childStarted = new CountDownLatch(1);
        CountDownLatch childEnded = new CountDownLatch(1);
        FunctionNode<Object, String> child =
            FunctionNodes.of(
                "child",
                Object.class,
                String.class,
                (ctx, in) -> {
                  childStarted.countDown();
                  Uninterruptibles.sleepUninterruptibly(Duration.ofMillis(50));
                  childEnded.countDown();
                  return "child out";
                });
        FunctionNode<Object, Object> caller =
            FunctionNodes.builder(Object.class, Object.class)
                .name("caller")
                .rerunOnResume(true)
                .body((ctx, in) -> ctx.runNode(child, null).blockingGet())
                .build();
        FunctionNode<Object, Void> failing =
            FunctionNodes.of(
                "failing",
                Object.class,
                Void.class,
                (ctx, in) -> {
                  childStarted.await();
                  throw new IllegalStateException("fails");
                });
        Workflow parent =
            Workflow.builder()
                .name("wf")
                .edges(new Edge(Start.INSTANCE, caller), new Edge(Start.INSTANCE, failing))
                .build();

        RunResult result = runOnFreshThreads(parent, childEnded);

        assertThat(result.error()).isInstanceOf(IllegalStateException.class);
      }
    } finally {
      RxJavaPlugins.setErrorHandler(previousErrorHandler);
    }

    assertThat(undeliverable).isEmpty();
  }

  @Test
  public void customNode_runNodeAfterItsAttemptEnded_isRejected() {
    // For a node that is not a FunctionNode, only the attempt's close rejects new work.
    AtomicInteger childRuns = new AtomicInteger();
    FunctionNode<Object, String> child =
        FunctionNodes.of(
            "child",
            Object.class,
            String.class,
            (ctx, in) -> {
              childRuns.incrementAndGet();
              return "child out";
            });
    AtomicReference<Context> saved = new AtomicReference<>();
    Node starter = contextSaver(saved);

    RunResult result = run(chain(starter));

    result.assertCompleted();
    assertThrows(
        CancellationException.class,
        () -> saved.get().runNode(child, null).timeout(5, SECONDS).blockingGet());
    assertThat(childRuns.get()).isEqualTo(0);
  }

  @Test
  public void runNodeAfterItsAttemptEnded_callAlreadyCanceled_reportsNoUndeliverableError() {
    // A timer can fire after the call waiting on it was canceled, as RxJava's timers do.
    AtomicReference<CompletableObserver> timer = new AtomicReference<>();
    Completable lateTimer =
        new Completable() {
          @Override
          protected void subscribeActual(CompletableObserver observer) {
            observer.onSubscribe(Disposable.empty());
            timer.set(observer);
          }
        };
    FunctionNode<Object, String> child =
        FunctionNodes.of("child", Object.class, String.class, (ctx, in) -> "child out");
    AtomicReference<Context> saved = new AtomicReference<>();
    Node starter = contextSaver(saved);
    run(chain(starter)).assertCompleted();
    List<Throwable> undeliverable = new CopyOnWriteArrayList<>();
    var previousErrorHandler = RxJavaPlugins.getErrorHandler();
    RxJavaPlugins.setErrorHandler(undeliverable::add);

    try {
      Disposable call =
          Flowable.just(1)
              .flatMapMaybe(unused -> lateTimer.andThen(saved.get().runNode(child, null)))
              .subscribe(output -> {}, error -> {});
      call.dispose();
      timer.get().onComplete();
    } finally {
      RxJavaPlugins.setErrorHandler(previousErrorHandler);
    }

    assertThat(undeliverable).isEmpty();
  }

  @Test
  public void callerEnds_childStillStartingOnAnotherThread_neverRunsAndReportsNoUndeliverableError()
      throws Exception {
    // "child" passes the caller's checks, then is held until the run ends, before its attempt.
    CountDownLatch childStarting = new CountDownLatch(1);
    CountDownLatch runEnded = new CountDownLatch(1);
    AtomicInteger childRuns = new AtomicInteger();
    Node child =
        new Node() {
          @Override
          public String name() {
            return "child";
          }

          // Called as the runner sets up the child's attempt.
          @Override
          public String description() {
            childStarting.countDown();
            var unused = Uninterruptibles.awaitUninterruptibly(runEnded, 10, SECONDS);
            return "";
          }

          @Override
          public Flowable<?> runNode(Context context, @Nullable Object nodeInput) {
            childRuns.incrementAndGet();
            return Flowable.just("child out");
          }
        };
    AtomicReference<Thread> starter = new AtomicReference<>();
    FunctionNode<Content, String> caller =
        FunctionNodes.builder(Content.class, String.class)
            .name("caller")
            .rerunOnResume(true)
            .body((ctx, message) -> {
              Thread thread =
                  new Thread(() -> {
                    var unused = ctx.runNode(child, null).onErrorComplete().subscribe();
                  });
              starter.set(thread);
              thread.start();
              childStarting.await();
              return "caller out";
            })
            .build();
    List<Throwable> undeliverable = new CopyOnWriteArrayList<>();
    var previousErrorHandler = RxJavaPlugins.getErrorHandler();
    RxJavaPlugins.setErrorHandler(undeliverable::add);

    RunResult result;
    try {
      result = run(chain(caller));
    } finally {
      runEnded.countDown();
      Thread thread = starter.get();
      if (thread != null) {
        thread.join(SECONDS.toMillis(10));
      }
      RxJavaPlugins.setErrorHandler(previousErrorHandler);
    }

    result.assertCompleted();
    assertThat(starter.get().isAlive()).isFalse();
    assertThat(childRuns.get()).isEqualTo(0);
    assertThat(undeliverable).isEmpty();
  }

  @Test
  public void parentFailureWithRetry_childLeftRunningByAFinishedNode_isCanceledWhenTheNodeEnds()
      throws Exception {
    // "caller" gives up on "inner" and returns, then "failing" fails "wf", which retries.
    List<String> timeline = new CopyOnWriteArrayList<>();
    CountDownLatch callerReturned = new CountDownLatch(1);
    CountDownLatch firstStarted = new CountDownLatch(1);
    CountDownLatch secondStarted = new CountDownLatch(1);
    CountDownLatch firstEnded = new CountDownLatch(1);
    AtomicInteger callerRuns = new AtomicInteger();
    AtomicInteger failingRuns = new AtomicInteger();
    Workflow inner =
        firstThenSecond(Duration.ofMillis(300), timeline, firstStarted, firstEnded, secondStarted);
    FunctionNode<Object, String> caller =
        FunctionNodes.builder(Object.class, String.class)
            .name("caller")
            .rerunOnResume(true)
            .body((ctx, in) -> {
              if (callerRuns.incrementAndGet() == 1) {
                Future<Object> innerOutput = ctx.runNode(inner, null).toFuture();
                firstStarted.await();
                try {
                  innerOutput.get(100, MILLISECONDS);
                } catch (TimeoutException e) {
                  timeline.add("gave up");
                }
                callerReturned.countDown();
              }
              return "caller out";
            })
            .build();
    FunctionNode<Object, Void> failing =
        FunctionNodes.of(
            "failing",
            Object.class,
            Void.class,
            (ctx, in) -> {
              if (failingRuns.incrementAndGet() == 1) {
                callerReturned.await();
                throw new IllegalStateException("fails");
              }
              var unused = secondStarted.await(400, MILLISECONDS);
              return null;
            });
    Workflow parent =
        Workflow.builder()
            .name("wf")
            .edges(new Edge(Start.INSTANCE, caller), new Edge(Start.INSTANCE, failing))
            .config(retrying(2))
            .build();

    RunResult result = runOnFreshThreads(parent, firstEnded);

    assertThat(timeline).containsExactly("gave up", "first end").inOrder();
    result.assertCompleted();
  }

  @Test
  public void parentTimeout_childIgnoringTheInterrupt_failsOnlyAfterItReturns() throws Exception {
    // No second run starts, so the child's body returns after 1 s.
    StubbornBody body = new StubbornBody();
    Workflow parent =
        Workflow.builder()
            .name("wf")
            .edges(
                new Edge(
                    Start.INSTANCE, FunctionNodes.of("child", Object.class, String.class, body)))
            .config(NodeConfig.builder().timeout(Duration.ofMillis(500)).build())
            .build();

    RunResult result =
        run(
            parent,
            /* scheduler= */ null,
            event -> {
              if (event.errorCode().isPresent()) {
                body.timeline.add("error event");
              }
            });
    assertThat(body.firstReturned.await(10, SECONDS)).isTrue();

    assertThat(body.timeline).containsExactly("start 1", "end 1", "error event").inOrder();
    assertThat(result.errorMessage("NodeTimeoutException")).contains("'wf'");
  }

  @Test
  public void parentTimeoutWithRetry_graphChildIgnoringTheInterrupt_retryStartsOnlyAfterItReturns()
      throws Exception {
    // The default scheduler can hand the retry's child the thread the canceled body still holds.
    StubbornBody body = new StubbornBody();
    Workflow parent =
        Workflow.builder()
            .name("wf")
            .edges(
                new Edge(
                    Start.INSTANCE, FunctionNodes.of("child", Object.class, String.class, body)))
            .config(
                NodeConfig.builder()
                    .timeout(Duration.ofMillis(500))
                    .retryConfig(instantRetry(2))
                    .build())
            .build();

    RunResult result = run(parent);
    assertThat(body.firstReturned.await(10, SECONDS)).isTrue();

    assertThat(body.timeline).containsExactly("start 1", "end 1", "start 2").inOrder();
    result.assertCompleted();
    assertThat(result.outputAt("wf@1/child@1")).isEqualTo("retried");
  }

  @Test
  public void parentTimeoutWithRetry_runNodeChildIgnoringTheInterrupt_retryStartsAfterIt()
      throws Exception {
    // The caller's own body returns at the interrupt; only its child ignores it.
    StubbornBody body = new StubbornBody();
    FunctionNode<Object, String> child =
        FunctionNodes.of("child", Object.class, String.class, body);
    FunctionNode<Content, Object> caller =
        FunctionNodes.builder(Content.class, Object.class)
            .name("caller")
            .rerunOnResume(true)
            .config(
                NodeConfig.builder()
                    .timeout(Duration.ofMillis(500))
                    .retryConfig(instantRetry(2))
                    .build())
            .body((ctx, message) -> ctx.runNode(child, null).blockingGet())
            .build();

    RunResult result = runOnFreshThreads(chain(caller), body.firstReturned);

    assertThat(body.timeline).containsExactly("start 1", "end 1", "start 2").inOrder();
    result.assertCompleted();
    assertThat(result.outputAt("wf@1/caller@1")).isEqualTo("retried");
  }

  @Test
  public void toolNodeTimeoutWithRetry_callStillRunning_retryStartsOnlyAfterItReturns()
      throws Exception {
    // The tool blocks as its Single is subscribed, and a timeout does not interrupt it.
    StubbornTool target = new StubbornTool();
    Node tool =
        ToolNodes.asNode(
            FunctionTool.create(target, "call"),
            "tool",
            NodeConfig.builder()
                .timeout(Duration.ofMillis(500))
                .retryConfig(instantRetry(2))
                .build());

    RunResult result =
        runOnFreshThreads(
            chain(emitter("args", ImmutableMap.of()), tool), target.body.firstReturned);

    assertThat(target.body.timeline).containsExactly("start 1", "end 1", "start 2").inOrder();
    result.assertCompleted();
    assertThat(result.outputAt("wf@1/tool@1")).isEqualTo(ImmutableMap.of("result", "retried"));
  }

  @Test
  public void toolNodeTimeoutWithRetry_callThatStopsOnDispose_isCanceledAtTheTimeout()
      throws Exception {
    // The first call blocks as it is subscribed until a dispose releases it.
    CancelableTool target = new CancelableTool();
    Node tool =
        ToolNodes.asNode(
            FunctionTool.create(target, "call"),
            "tool",
            NodeConfig.builder()
                .timeout(Duration.ofMillis(300))
                .retryConfig(instantRetry(2))
                .build());

    RunResult result = runOnFreshThreads(chain(emitter("args", ImmutableMap.of()), tool));

    assertThat(target.timeline)
        .containsExactly("start 1", "canceled 1", "released 1", "start 2")
        .inOrder();
    result.assertCompleted();
    assertThat(result.outputAt("wf@1/tool@1")).isEqualTo(ImmutableMap.of("result", "retried"));
  }

  @Test
  public void toolNodeTimeout_callThatThrowsAfterTheTimeout_reportsNoUndeliverableError()
      throws Exception {
    // runAsync itself blocks past the timeout, then throws instead of returning a Single.
    CountDownLatch thrown = new CountDownLatch(1);
    BaseTool target =
        new BaseTool("call", "Blocks, then throws.") {
          @Override
          public Single<Map<String, Object>> runAsync(
              Map<String, Object> args, ToolContext toolContext) {
            Uninterruptibles.sleepUninterruptibly(Duration.ofMillis(400));
            thrown.countDown();
            throw new IllegalStateException("thrown after the timeout");
          }
        };
    Node tool =
        ToolNodes.asNode(
            target, "tool", NodeConfig.builder().timeout(Duration.ofMillis(100)).build());
    List<Throwable> undeliverable = new CopyOnWriteArrayList<>();
    var previousErrorHandler = RxJavaPlugins.getErrorHandler();
    RxJavaPlugins.setErrorHandler(undeliverable::add);

    RunResult result;
    try {
      result = runOnFreshThreads(chain(emitter("args", ImmutableMap.of()), tool), thrown);
    } finally {
      RxJavaPlugins.setErrorHandler(previousErrorHandler);
    }

    assertThat(result.errorMessage("NodeTimeoutException")).contains("'tool'");
    assertThat(undeliverable).isEmpty();
  }

  @Test
  public void siblingFailure_toolWhoseCleanupThrows_failsTheRunWithTheSiblingsError()
      throws Exception {
    CountDownLatch started = new CountDownLatch(1);
    Node args = emitter("args", ImmutableMap.of());
    Node tool = ToolNodes.asNode(cleanupThrowingTool(started), "tool");
    FunctionNode<Object, Void> failing =
        FunctionNodes.of(
            "failing",
            Object.class,
            Void.class,
            (ctx, in) -> {
              started.await();
              throw new IllegalStateException("bad input");
            });
    Workflow parent =
        Workflow.builder()
            .name("wf")
            .edges(
                new Edge(Start.INSTANCE, args),
                new Edge(args, tool),
                new Edge(Start.INSTANCE, failing))
            .build();
    List<Throwable> undeliverable = new CopyOnWriteArrayList<>();
    var previousErrorHandler = RxJavaPlugins.getErrorHandler();
    RxJavaPlugins.setErrorHandler(undeliverable::add);

    RunResult result;
    try {
      result = runOnFreshThreads(parent);
    } finally {
      RxJavaPlugins.setErrorHandler(previousErrorHandler);
    }

    assertThat(result.error()).hasMessageThat().isEqualTo("bad input");
    assertThat(undeliverable).hasSize(1);
    assertThat(undeliverable.get(0)).hasCauseThat().hasMessageThat().contains("connection reset");
  }

  @Test
  public void toolNodeTimeout_toolWhoseCleanupThrows_failsWithTheTimeout() throws Exception {
    Node tool =
        ToolNodes.asNode(
            cleanupThrowingTool(new CountDownLatch(1)),
            "tool",
            NodeConfig.builder().timeout(Duration.ofMillis(100)).build());
    List<Throwable> undeliverable = new CopyOnWriteArrayList<>();
    var previousErrorHandler = RxJavaPlugins.getErrorHandler();
    RxJavaPlugins.setErrorHandler(undeliverable::add);

    RunResult result;
    try {
      result = runOnFreshThreads(chain(emitter("args", ImmutableMap.of()), tool));
    } finally {
      RxJavaPlugins.setErrorHandler(previousErrorHandler);
    }

    assertThat(result.error()).isInstanceOf(NodeTimeoutException.class);
    assertThat(undeliverable).hasSize(1);
    assertThat(undeliverable.get(0)).hasCauseThat().hasMessageThat().contains("connection reset");
  }

  @Test
  public void nodeTimeout_runNodeChildWhoseCancelThrows_failsWithTheTimeout() throws Exception {
    Node child = cleanupThrowingNode("child", NodeConfig.builder().build(), new CountDownLatch(1));
    FunctionNode<Content, String> caller =
        FunctionNodes.builder(Content.class, String.class)
            .name("caller")
            .rerunOnResume(true)
            .config(NodeConfig.builder().timeout(Duration.ofMillis(200)).build())
            .body((ctx, message) -> {
              var unused = ctx.runNode(child, null).blockingGet();
              return "done";
            })
            .build();
    List<Throwable> undeliverable = new CopyOnWriteArrayList<>();
    var previousErrorHandler = RxJavaPlugins.getErrorHandler();
    RxJavaPlugins.setErrorHandler(undeliverable::add);

    RunResult result;
    try {
      result = runOnFreshThreads(chain(caller));
    } finally {
      RxJavaPlugins.setErrorHandler(previousErrorHandler);
    }

    assertThat(result.error()).isInstanceOf(NodeTimeoutException.class);
    assertThat(undeliverable).hasSize(1);
    assertThat(undeliverable.get(0)).hasCauseThat().hasMessageThat().contains("connection reset");
  }

  @Test
  public void siblingFailure_graphNodeWhoseCancelThrows_failsTheRunWithTheSiblingsError()
      throws Exception {
    CountDownLatch started = new CountDownLatch(1);
    Node stuck = cleanupThrowingNode("stuck", NodeConfig.builder().build(), started);
    FunctionNode<Object, Void> failing =
        FunctionNodes.of(
            "failing",
            Object.class,
            Void.class,
            (ctx, in) -> {
              assertThat(started.await(5, SECONDS)).isTrue();
              throw new IllegalStateException("bad input");
            });
    Workflow parent =
        Workflow.builder()
            .name("wf")
            .edges(new Edge(Start.INSTANCE, stuck), new Edge(Start.INSTANCE, failing))
            .build();
    List<Throwable> undeliverable = new CopyOnWriteArrayList<>();
    var previousErrorHandler = RxJavaPlugins.getErrorHandler();
    RxJavaPlugins.setErrorHandler(undeliverable::add);

    RunResult result;
    try {
      result = runOnFreshThreads(parent);
    } finally {
      RxJavaPlugins.setErrorHandler(previousErrorHandler);
    }

    assertThat(result.error()).hasMessageThat().isEqualTo("bad input");
    assertThat(undeliverable).hasSize(1);
    assertThat(undeliverable.get(0)).hasCauseThat().hasMessageThat().contains("connection reset");
  }

  @Test
  public void nodeTimeout_nodeWhoseCancelThrows_failsWithTheTimeout() throws Exception {
    Node stuck =
        cleanupThrowingNode(
            "stuck",
            NodeConfig.builder().timeout(Duration.ofMillis(200)).build(),
            new CountDownLatch(1));
    List<Throwable> undeliverable = new CopyOnWriteArrayList<>();
    var previousErrorHandler = RxJavaPlugins.getErrorHandler();
    RxJavaPlugins.setErrorHandler(undeliverable::add);

    RunResult result;
    try {
      result = runOnFreshThreads(chain(stuck));
    } finally {
      RxJavaPlugins.setErrorHandler(previousErrorHandler);
    }

    assertThat(result.error()).isInstanceOf(NodeTimeoutException.class);
    assertThat(undeliverable).hasSize(1);
    assertThat(undeliverable.get(0)).hasCauseThat().hasMessageThat().contains("connection reset");
  }

  @Test
  public void siblingFailureWithRetry_childIgnoringTheInterrupt_retryStartsOnlyAfterItReturns()
      throws Exception {
    // "failing" fails its first run once "child" has started, which cancels "child".
    StubbornBody body = new StubbornBody();
    AtomicInteger failingRuns = new AtomicInteger();
    FunctionNode<Object, Void> failing =
        FunctionNodes.of(
            "failing",
            Object.class,
            Void.class,
            (ctx, in) -> {
              if (failingRuns.incrementAndGet() == 1) {
                body.firstStarted.await();
                throw new IllegalStateException("first run fails");
              }
              return null;
            });
    Workflow parent =
        Workflow.builder()
            .name("wf")
            .edges(
                new Edge(
                    Start.INSTANCE, FunctionNodes.of("child", Object.class, String.class, body)),
                new Edge(Start.INSTANCE, failing))
            .config(retrying(2))
            .build();

    RunResult result = runOnFreshThreads(parent, body.firstReturned);

    assertThat(body.timeline).containsExactly("start 1", "end 1", "start 2").inOrder();
    result.assertCompleted();
    assertThat(result.outputAt("wf@1/child@1")).isEqualTo("retried");
  }

  @Test
  public void caughtChildFailure_siblingIgnoringTheInterrupt_fallbackStartsOnlyAfterItReturns()
      throws Exception {
    // "inner" fails once "failing" throws, which cancels "child"; "caller" then runs a fallback.
    StubbornBody body = new StubbornBody();
    FunctionNode<Object, Void> failing =
        FunctionNodes.of(
            "failing",
            Object.class,
            Void.class,
            (ctx, in) -> {
              body.firstStarted.await();
              throw new IllegalStateException("fails");
            });
    Workflow inner =
        Workflow.builder()
            .name("inner")
            .edges(
                new Edge(
                    Start.INSTANCE, FunctionNodes.of("child", Object.class, String.class, body)),
                new Edge(Start.INSTANCE, failing))
            .build();
    FunctionNode<Object, String> fallback =
        FunctionNodes.of(
            "fallback",
            Object.class,
            String.class,
            (ctx, in) -> {
              body.timeline.add("fallback");
              return "fallback";
            });
    FunctionNode<Content, Object> caller =
        FunctionNodes.builder(Content.class, Object.class)
            .name("caller")
            .rerunOnResume(true)
            .body((ctx, message) -> {
              try {
                return ctx.runNode(inner, null).blockingGet();
              } catch (DynamicNodeFailedException e) {
                body.timeline.add("caught");
                return ctx.runNode(fallback, null).blockingGet();
              }
            })
            .build();

    RunResult result = runOnFreshThreads(chain(caller), body.firstReturned);

    assertThat(body.timeline).containsExactly("start 1", "end 1", "caught", "fallback").inOrder();
    result.assertCompleted();
    assertThat(result.outputAt("wf@1/caller@1")).isEqualTo("fallback");
  }

  @Test
  public void successfulBody_childItDidNotWaitFor_isCanceledBeforeTheSuccessorRuns()
      throws Exception {
    // "caller" starts "child" without waiting for it and returns.
    List<String> timeline = new CopyOnWriteArrayList<>();
    CountDownLatch childStarted = new CountDownLatch(1);
    FunctionNode<Object, String> child =
        FunctionNodes.of(
            "child",
            Object.class,
            String.class,
            (ctx, in) -> {
              childStarted.countDown();
              try {
                Thread.sleep(5_000);
                timeline.add("child finished");
              } catch (InterruptedException e) {
                timeline.add("child canceled");
              }
              return "child out";
            });
    FunctionNode<Content, String> caller =
        FunctionNodes.builder(Content.class, String.class)
            .name("caller")
            .rerunOnResume(true)
            .body((ctx, message) -> {
              Disposable unused = ctx.runNode(child, null).subscribe(output -> {}, error -> {});
              childStarted.await();
              return "caller out";
            })
            .build();
    FunctionNode<Object, String> next =
        FunctionNodes.of(
            "next",
            Object.class,
            String.class,
            (ctx, in) -> {
              timeline.add("next");
              return "next out";
            });

    RunResult result = runOnFreshThreads(chain(caller, next));

    assertThat(timeline).containsExactly("child canceled", "next").inOrder();
    result.assertCompleted();
  }

  @Test
  public void failureWithRetry_childTheBodyLeftRunning_retryStartsOnlyAfterItReturns()
      throws Exception {
    // The first run starts "child" without waiting for it, then fails.
    StubbornBody body = new StubbornBody();
    FunctionNode<Object, String> child =
        FunctionNodes.of("child", Object.class, String.class, body);
    AtomicInteger runs = new AtomicInteger();
    FunctionNode<Content, String> caller =
        FunctionNodes.builder(Content.class, String.class)
            .name("caller")
            .rerunOnResume(true)
            .config(retrying(2))
            .body((ctx, message) -> {
              if (runs.incrementAndGet() > 1) {
                body.timeline.add("retry");
                return "retried";
              }
              Disposable unused = ctx.runNode(child, null).subscribe(output -> {}, error -> {});
              body.firstStarted.await();
              throw new IllegalStateException("first run fails");
            })
            .build();

    RunResult result = runOnFreshThreads(chain(caller), body.firstReturned);

    assertThat(body.timeline).containsExactly("start 1", "end 1", "retry").inOrder();
    result.assertCompleted();
    assertThat(result.outputAt("wf@1/caller@1")).isEqualTo("retried");
  }

  @Test
  public void failureWithRetry_childLeftRunningUnderARunId_isCanceledAndRunsAgainInTheRetry()
      throws Exception {
    // As in Kotlin, the retry does not join the run its failed attempt left behind.
    List<String> timeline = new CopyOnWriteArrayList<>();
    CountDownLatch childStarted = new CountDownLatch(1);
    AtomicInteger childRuns = new AtomicInteger();
    FunctionNode<Object, String> child =
        FunctionNodes.of(
            "child",
            Object.class,
            String.class,
            (ctx, in) -> {
              int run = childRuns.incrementAndGet();
              if (run == 1) {
                childStarted.countDown();
                try {
                  Thread.sleep(2_000);
                } catch (InterruptedException e) {
                  timeline.add("child 1 canceled");
                  throw e;
                }
              }
              timeline.add("child " + run);
              return "out " + run;
            });
    RunNodeConfig sameRun = RunNodeConfig.builder().runId("k").build();
    AtomicInteger attempts = new AtomicInteger();
    FunctionNode<Content, Object> caller =
        FunctionNodes.builder(Content.class, Object.class)
            .name("caller")
            .rerunOnResume(true)
            .config(retrying(2))
            .body((ctx, message) -> {
              if (attempts.incrementAndGet() == 1) {
                Future<Object> unused = ctx.runNode(child, null, sameRun).toFuture();
                childStarted.await();
                throw new IllegalStateException("first attempt fails");
              }
              return ctx.runNode(child, null, sameRun).blockingGet();
            })
            .build();

    RunResult result = runOnFreshThreads(chain(caller));

    assertThat(timeline).containsExactly("child 1 canceled", "child 2").inOrder();
    result.assertCompleted();
    assertThat(result.outputAt("wf@1/caller@1")).isEqualTo("out 2");
  }

  @Test
  public void pause_childLeftRunning_isCanceledAndRunsAgainOnResume() {
    // As in Kotlin, the pause ends the attempt, so the resume runs "worker" from the start.
    List<String> timeline = new CopyOnWriteArrayList<>();
    CountDownLatch workerStarted = new CountDownLatch(1);
    AtomicInteger workerRuns = new AtomicInteger();
    FunctionNode<Object, String> worker =
        FunctionNodes.of(
            "worker",
            Object.class,
            String.class,
            (ctx, in) -> {
              int run = workerRuns.incrementAndGet();
              if (run == 1) {
                workerStarted.countDown();
                try {
                  Thread.sleep(2_000);
                } catch (InterruptedException e) {
                  timeline.add("worker 1 canceled");
                  throw e;
                }
              }
              timeline.add("worker " + run);
              return "w" + run;
            });
    FunctionNode<Content, Object> asker =
        FunctionNodes.builder(Content.class, Object.class)
            .name("asker")
            .rerunOnResume(true)
            .body((ctx, message) -> {
              if (!ctx.resumeInputs().containsKey("q_1")) {
                Disposable unused = ctx.runNode(worker).subscribe(output -> {}, error -> {});
                workerStarted.await();
                return FunctionNodes.requestInput("q_1");
              }
              return ctx.runNode(worker).blockingGet();
            })
            .build();
    WorkflowSession session = new WorkflowSession(chain(asker, captureInput("reply")));

    var unused = session.turn(go());
    ImmutableList<Event> events = session.turn(requestResult("q_1", "yes"));

    assertThat(timeline).containsExactly("worker 1 canceled", "worker 2").inOrder();
    assertThat(replyInput(events)).isEqualTo("w2");
  }

  @Test
  public void pause_childThatWaitsForOutputLeftRunning_isCanceledAndRunsAgainOnResume() {
    // As in Python, "talker" runs again on resume even though its canceled run looks finished.
    CountDownLatch emitted = new CountDownLatch(1);
    AtomicInteger talkerRuns = new AtomicInteger();
    FunctionNode<Object, String> talker =
        FunctionNodes.builder(Object.class, String.class)
            .name("talker")
            .waitForOutput(true)
            .body((ctx, in) -> {
              int run = talkerRuns.incrementAndGet();
              ctx.emit(text("working"));
              if (run == 1) {
                emitted.countDown();
                Thread.sleep(2_000);
              }
              return "t" + run;
            })
            .build();
    FunctionNode<Content, Object> asker =
        FunctionNodes.builder(Content.class, Object.class)
            .name("asker")
            .rerunOnResume(true)
            .body((ctx, message) -> {
              if (!ctx.resumeInputs().containsKey("q_1")) {
                Disposable unused = ctx.runNode(talker).subscribe(output -> {}, error -> {});
                emitted.await();
                return FunctionNodes.requestInput("q_1");
              }
              return ctx.runNode(talker).blockingGet();
            })
            .build();
    WorkflowSession session = new WorkflowSession(chain(asker, captureInput("reply")));

    var unused = session.turn(go());
    ImmutableList<Event> events = session.turn(requestResult("q_1", "yes"));

    assertThat(talkerRuns.get()).isEqualTo(2);
    assertThat(replyInput(events)).isEqualTo("t2");
  }

  @Test
  public void runDisposed_childABodyDidNotWaitFor_isCanceled() throws Exception {
    // "caller" starts "child" without waiting for it, then sleeps until the run is disposed.
    CountDownLatch childStarted = new CountDownLatch(1);
    CountDownLatch childEnded = new CountDownLatch(1);
    AtomicReference<String> childOutcome = new AtomicReference<>();
    FunctionNode<Object, String> child =
        FunctionNodes.of(
            "child",
            Object.class,
            String.class,
            (ctx, in) -> {
              childStarted.countDown();
              try {
                Thread.sleep(5_000);
                childOutcome.set("finished");
              } catch (InterruptedException e) {
                childOutcome.set("canceled");
              }
              childEnded.countDown();
              return "child out";
            });
    FunctionNode<Content, String> caller =
        FunctionNodes.builder(Content.class, String.class)
            .name("caller")
            .rerunOnResume(true)
            .body((ctx, message) -> {
              Disposable unused = ctx.runNode(child, null).subscribe(output -> {}, error -> {});
              Thread.sleep(60_000);
              return "caller out";
            })
            .build();
    ExecutorService executor = Executors.newCachedThreadPool();
    try {
      Runner runner = runner(chain(caller), Schedulers.from(executor));
      Session session = runner.sessionService().createSession(APP, USER).blockingGet();
      Disposable run =
          runner.runAsync(USER, session.id(), Content.fromParts(Part.fromText("go"))).subscribe();
      assertThat(childStarted.await(10, SECONDS)).isTrue();

      run.dispose();

      assertThat(childEnded.await(10, SECONDS)).isTrue();
      assertThat(childOutcome.get()).isEqualTo("canceled");
    } finally {
      executor.shutdownNow();
    }
  }

  @Test
  public void nodeTimeout_oneThreadRunnerWithABusySibling_failsTheRunAndCancelsTheSibling()
      throws Exception {
    // Once "sleeper" times out, a task it queues and "busy" hold the one thread until released.
    // Both nodes have a timeout, so both start through the same hops and "sleeper" starts first.
    List<String> timeline = Collections.synchronizedList(new ArrayList<>());
    CountDownLatch release = new CountDownLatch(1);
    ExecutorService executor = Executors.newSingleThreadExecutor();
    Scheduler one = Schedulers.from(executor);
    FunctionNode<Content, String> sleeper =
        FunctionNodes.builder(Content.class, String.class)
            .name("sleeper")
            .config(NodeConfig.builder().timeout(Duration.ofMillis(200)).build())
            .scheduler(one)
            .body((ctx, message) -> {
              timeline.add("sleeper started");
              try {
                Thread.sleep(60_000);
              } catch (InterruptedException e) {
                executor.execute(() -> Uninterruptibles.awaitUninterruptibly(release));
              }
              return "slept";
            })
            .build();
    FunctionNode<Content, String> busy =
        FunctionNodes.builder(Content.class, String.class)
            .name("busy")
            .config(NodeConfig.builder().timeout(Duration.ofHours(1)).build())
            .scheduler(one)
            .body((ctx, message) -> {
              timeline.add("busy started");
              release.await();
              timeline.add("busy finished");
              return "done";
            })
            .build();
    Workflow workflow =
        Workflow.builder()
            .name("wf")
            .edges(new Edge(Start.INSTANCE, sleeper), new Edge(Start.INSTANCE, busy))
            .build();
    Runner runner = runner(workflow, one);
    Session session = runner.sessionService().createSession(APP, USER).blockingGet();
    TestSubscriber<Event> subscriber = new TestSubscriber<>();

    boolean runEnded;
    try {
      runner
          .runAsync(USER, session.id(), Content.fromParts(Part.fromText("go")))
          .subscribe(subscriber);
      runEnded = subscriber.await(5, SECONDS);
    } finally {
      subscriber.cancel();
      release.countDown();
      executor.shutdownNow();
    }

    assertThat(timeline).isNotEmpty();
    assertThat(timeline.get(0)).isEqualTo("sleeper started");
    assertWithMessage("whether the run ended within 5 s").that(runEnded).isTrue();
    assertThat(timeline).doesNotContain("busy finished");
    subscriber.assertError(NodeTimeoutException.class);
  }

  @Test
  public void
      inlineSchedulerWithInterruptedCaller_nodeTimeout_deliversTheFailureOnAnUninterruptedThread()
          throws Exception {
    // The body outlives its timeout on the caller's interrupted thread.
    AtomicReference<Boolean> errorOnInterruptedThread = new AtomicReference<>();
    FunctionNode<Content, String> stubborn =
        FunctionNodes.builder(Content.class, String.class)
            .name("stubborn")
            .config(NodeConfig.builder().timeout(Duration.ofMillis(200)).build())
            .scheduler(Schedulers.trampoline())
            .body((ctx, message) -> {
              Uninterruptibles.sleepUninterruptibly(400, MILLISECONDS);
              return "late";
            })
            .build();
    BasePlugin observer =
        new BasePlugin("observer") {
          @Override
          public Maybe<Event> onEventCallback(InvocationContext context, Event event) {
            if (event.errorCode().isPresent()) {
              errorOnInterruptedThread.set(Thread.currentThread().isInterrupted());
            }
            return Maybe.empty();
          }
        };
    Runner runner =
        Runner.builder()
            .app(App.builder().name(APP).rootNode(chain(stubborn)).plugins(observer).build())
            .scheduler(Schedulers.trampoline())
            .build();
    Session session = runner.sessionService().createSession(APP, USER).blockingGet();
    TestSubscriber<Event> subscriber = new TestSubscriber<>();
    ExecutorService caller = Executors.newSingleThreadExecutor();

    boolean runEnded;
    try {
      var unused =
          caller.submit(() -> {
            Thread.currentThread().interrupt();
            runner
                .runAsync(USER, session.id(), Content.fromParts(Part.fromText("go")))
                .subscribe(subscriber);
            return Thread.interrupted();
          });
      runEnded = subscriber.await(5, SECONDS);
    } finally {
      subscriber.cancel();
      caller.shutdownNow();
    }

    assertWithMessage("whether the run ended within 5 s").that(runEnded).isTrue();
    subscriber.assertError(NodeTimeoutException.class);
    assertWithMessage("whether the error event reached plugins on an interrupted thread")
        .that(errorOnInterruptedThread.get())
        .isFalse();
  }

  @Test
  public void nodeTimeout_bodyOutlivingItsTimeout_deliversTheFailureOffTheComputationPool()
      throws Exception {
    // The attempt waits for the body, so its failure goes on from the thread that ends the wait.
    AtomicReference<String> errorThread = new AtomicReference<>();
    FunctionNode<Content, String> stubborn =
        FunctionNodes.builder(Content.class, String.class)
            .name("stubborn")
            .config(NodeConfig.builder().timeout(Duration.ofMillis(200)).build())
            .body((ctx, message) -> {
              Uninterruptibles.sleepUninterruptibly(400, MILLISECONDS);
              return "late";
            })
            .build();
    BasePlugin observer =
        new BasePlugin("observer") {
          @Override
          public Maybe<Event> onEventCallback(InvocationContext context, Event event) {
            if (event.errorCode().isPresent()) {
              errorThread.set(Thread.currentThread().getName());
            }
            return Maybe.empty();
          }
        };
    Runner runner =
        Runner.builder()
            .app(App.builder().name(APP).rootNode(chain(stubborn)).plugins(observer).build())
            .build();
    Session session = runner.sessionService().createSession(APP, USER).blockingGet();

    TestSubscriber<Event> subscriber =
        runner.runAsync(USER, session.id(), Content.fromParts(Part.fromText("go"))).test();

    assertWithMessage("whether the run ended within 5 s")
        .that(subscriber.await(5, SECONDS))
        .isTrue();
    subscriber.assertError(NodeTimeoutException.class);
    assertThat(errorThread.get()).isNotNull();
    assertThat(errorThread.get()).doesNotContain("Computation");
  }

  @Test
  public void runCanceled_whileAPluginHandlesAFailureAfterAWait_doesNotInterruptThePlugin()
      throws Exception {
    // The attempt waits for its body, then sends its failure from an io thread.
    CountDownLatch handling = new CountDownLatch(1);
    CountDownLatch canceled = new CountDownLatch(1);
    CountDownLatch handled = new CountDownLatch(1);
    AtomicBoolean interrupted = new AtomicBoolean();
    FunctionNode<Content, String> stubborn =
        FunctionNodes.builder(Content.class, String.class)
            .name("stubborn")
            .config(NodeConfig.builder().timeout(Duration.ofMillis(200)).build())
            .body((ctx, message) -> {
              Uninterruptibles.sleepUninterruptibly(400, MILLISECONDS);
              return "late";
            })
            .build();
    BasePlugin observer =
        new BasePlugin("observer") {
          @Override
          public Maybe<Event> onEventCallback(InvocationContext context, Event event) {
            if (event.errorCode().isPresent()) {
              handling.countDown();
              try {
                // Still handling the event when the run is canceled.
                if (!canceled.await(5, SECONDS) || Thread.currentThread().isInterrupted()) {
                  interrupted.set(true);
                }
              } catch (InterruptedException e) {
                interrupted.set(true);
                Thread.currentThread().interrupt();
              } finally {
                handled.countDown();
              }
            }
            return Maybe.empty();
          }
        };
    Runner runner =
        Runner.builder()
            .app(App.builder().name(APP).rootNode(chain(stubborn)).plugins(observer).build())
            .build();
    Session session = runner.sessionService().createSession(APP, USER).blockingGet();
    Disposable run =
        runner
            .runAsync(USER, session.id(), Content.fromParts(Part.fromText("go")))
            .subscribe(event -> {}, error -> {});

    try {
      assertThat(handling.await(5, SECONDS)).isTrue();
    } finally {
      run.dispose();
      canceled.countDown();
    }

    assertThat(handled.await(5, SECONDS)).isTrue();
    assertWithMessage("whether canceling the run interrupted the plugin")
        .that(interrupted.get())
        .isFalse();
  }

  @Test
  public void nodeTimeout_sleepingBodyOnBuilderScheduler_isInterrupted()
      throws InterruptedException {
    // An executor scheduler does not interrupt its task on its own when disposed.
    ExecutorService executor =
        Executors.newSingleThreadExecutor(task -> new Thread(task, "node-scheduler"));
    AtomicReference<String> interruptedOn = new AtomicReference<>();
    CountDownLatch interrupted = new CountDownLatch(1);
    FunctionNode<Content, String> sleeper =
        FunctionNodes.builder(Content.class, String.class)
            .name("sleeper")
            .config(NodeConfig.builder().timeout(Duration.ofSeconds(1)).build())
            .scheduler(Schedulers.from(executor))
            .body((ctx, message) -> {
              try {
                Thread.sleep(60_000);
              } catch (InterruptedException e) {
                interruptedOn.set(Thread.currentThread().getName());
                interrupted.countDown();
              }
              return "late";
            })
            .build();

    RunResult result;
    try {
      result = run(chain(sleeper));
      assertThat(interrupted.await(10, SECONDS)).isTrue();
    } finally {
      executor.shutdownNow();
    }

    assertThat(result.error()).isInstanceOf(NodeTimeoutException.class);
    assertThat(interruptedOn.get()).isEqualTo("node-scheduler");
  }

  @Test
  public void
      nodeTimeout_afterABodyOnAnotherSchedulerReturned_doesNotInterruptTheHandlingOfItsOutput() {
    // The run hops back to io(), the Runner's default, whose canceled observeOn would interrupt.
    ExecutorService executor = Executors.newCachedThreadPool();
    try {
      assertTimeoutLeavesTheOutputHandlerUninterrupted(Schedulers.from(executor));
    } finally {
      executor.shutdownNow();
    }
  }

  @Test
  public void nodeTimeout_afterTheBodyReturned_doesNotInterruptTheHandlingOfItsOutput() {
    // The node and the Runner default to io(), which interrupts a canceled subscribeOn.
    assertTimeoutLeavesTheOutputHandlerUninterrupted(/* nodeScheduler= */ null);
  }

  /** Times out a node on {@code nodeScheduler} while the caller still handles its output. */
  private static void assertTimeoutLeavesTheOutputHandlerUninterrupted(
      @Nullable Scheduler nodeScheduler) {
    FunctionNode<Content, String> quick =
        FunctionNodes.builder(Content.class, String.class)
            .name("quick")
            .config(NodeConfig.builder().timeout(Duration.ofSeconds(1)).build())
            .scheduler(nodeScheduler)
            .body((ctx, message) -> "out")
            .build();
    Runner runner = runner(chain(quick), /* scheduler= */ null);
    Session session = runner.sessionService().createSession(APP, USER).blockingGet();
    AtomicBoolean handled = new AtomicBoolean();
    AtomicBoolean interrupted = new AtomicBoolean();
    AtomicReference<Throwable> error = new AtomicReference<>();

    runner
        .runAsync(USER, session.id(), Content.fromParts(Part.fromText("go")))
        .doOnNext(event -> {
          if (RunResult.pathOf(event).equals("wf@1/quick@1") && event.output().isPresent()) {
            try {
              // Outlasts the timeout on the thread that delivers the node's output.
              Thread.sleep(2000);
              handled.set(true);
            } catch (InterruptedException e) {
              interrupted.set(true);
              Thread.currentThread().interrupt();
            }
          }
        })
        .timeout(30, SECONDS)
        .blockingSubscribe(event -> {}, error::set);

    assertWithMessage("whether the timeout interrupted the handler")
        .that(interrupted.get())
        .isFalse();
    assertWithMessage("whether the output event reached the handler").that(handled.get()).isTrue();
    assertThat(error.get()).isInstanceOf(NodeTimeoutException.class);
  }

  @Test
  public void runDisposed_bodyThatThrowsAfterTheInterrupt_reportsNoUndeliverableError()
      throws InterruptedException {
    CountDownLatch started = new CountDownLatch(1);
    CountDownLatch finished = new CountDownLatch(1);
    List<Throwable> undeliverable = new CopyOnWriteArrayList<>();
    var previousErrorHandler = RxJavaPlugins.getErrorHandler();
    ExecutorService executor = Executors.newCachedThreadPool();
    FunctionNode<Content, String> sleeper =
        FunctionNodes.builder(Content.class, String.class)
            .name("sleeper")
            .scheduler(Schedulers.from(executor))
            .body((ctx, message) -> {
              started.countDown();
              try {
                Thread.sleep(60_000);
                return "late";
              } finally {
                finished.countDown();
              }
            })
            .build();
    RxJavaPlugins.setErrorHandler(undeliverable::add);
    try {
      Runner runner = runner(chain(sleeper), Schedulers.from(executor));
      Session session = runner.sessionService().createSession(APP, USER).blockingGet();
      Disposable run =
          runner.runAsync(USER, session.id(), Content.fromParts(Part.fromText("go"))).subscribe();
      assertThat(started.await(10, SECONDS)).isTrue();

      run.dispose();
      assertThat(finished.await(10, SECONDS)).isTrue();
      executor.shutdown();
      assertThat(executor.awaitTermination(10, SECONDS)).isTrue();

      assertThat(undeliverable).isEmpty();
    } finally {
      RxJavaPlugins.setErrorHandler(previousErrorHandler);
      executor.shutdownNow();
    }
  }

  @Test
  public void runDisposed_bodyThatDelegatedItsOutput_doesNotConvertTheChildsOutput()
      throws InterruptedException {
    // Arrange: the child outputs a map, so only the node would convert it to a Constructed.
    CountDownLatch started = new CountDownLatch(1);
    ExecutorService executor = Executors.newCachedThreadPool();
    FunctionNode<Content, Constructed> router =
        FunctionNodes.builder(Content.class, Constructed.class)
            .name("router")
            .rerunOnResume(true)
            .scheduler(Schedulers.from(executor))
            .body((ctx, message) -> {
              Object unused =
                  ctx.runNode(
                          emitter("child", ImmutableMap.of("id", "a1")),
                          null,
                          RunNodeConfig.builder().useAsOutput(true).build())
                      .blockingGet();
              started.countDown();
              try {
                Thread.sleep(60_000);
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
              return null;
            })
            .build();
    Constructed.instances.set(0);
    try {
      Runner runner = runner(chain(router), /* scheduler= */ null);
      Session session = runner.sessionService().createSession(APP, USER).blockingGet();
      Disposable run =
          runner.runAsync(USER, session.id(), Content.fromParts(Part.fromText("go"))).subscribe();
      assertThat(started.await(10, SECONDS)).isTrue();

      run.dispose();
      executor.shutdown();
      assertThat(executor.awaitTermination(10, SECONDS)).isTrue();

      assertThat(Constructed.instances.get()).isEqualTo(0);
    } finally {
      executor.shutdownNow();
    }
  }

  @Test
  public void siblingFails_sleepingBody_isInterrupted() throws InterruptedException {
    // Arrange: the workflow cancels the nodes still running when one fails.
    CountDownLatch started = new CountDownLatch(1);
    CountDownLatch interrupted = new CountDownLatch(1);
    ExecutorService executor = Executors.newCachedThreadPool();
    FunctionNode<Content, Void> sleeper =
        FunctionNodes.builder(Content.class, Void.class)
            .name("sleeper")
            .scheduler(Schedulers.from(executor))
            .body((ctx, message) -> {
              started.countDown();
              try {
                Thread.sleep(60_000);
              } catch (InterruptedException e) {
                interrupted.countDown();
              }
              return null;
            })
            .build();
    FunctionNode<Content, Void> broken =
        FunctionNodes.of(
            "broken",
            Content.class,
            Void.class,
            (ctx, message) -> {
              if (!started.await(10, SECONDS)) {
                throw new IllegalStateException("sleeper never started");
              }
              throw new IOException("down");
            });
    Workflow workflow =
        Workflow.builder()
            .name("wf")
            .edges(new Edge(Start.INSTANCE, sleeper), new Edge(Start.INSTANCE, broken))
            .build();

    RunResult result;
    try {
      result = run(workflow);
      assertThat(interrupted.await(10, SECONDS)).isTrue();
    } finally {
      executor.shutdownNow();
    }

    assertThat(result.errorMessage("IOException")).isEqualTo("down");
  }

  @Test
  public void toBuilder_copy_keepsThePortsAndTheBody() {
    FunctionNode<Order, String> describe =
        FunctionNodes.of("describe", Order.class, String.class, (ctx, order) -> order.id());
    FunctionNode<Content, Object> makeOrder =
        FunctionNodes.of(
            "make_order",
            Content.class,
            Object.class,
            (ctx, message) -> ImmutableMap.of("id", "a1", "quantity", 3));

    RunResult result = run(chain(makeOrder, describe.toBuilder().name("copy").build()));

    result.assertCompleted();
    assertThat(result.outputAt("wf@1/copy@1")).isEqualTo("a1");
  }

  @Test
  public void toBuilder_copy_keepsTheScheduler() {
    ExecutorService executor =
        Executors.newSingleThreadExecutor(task -> new Thread(task, "node-scheduler"));
    FunctionNode<Content, String> where =
        FunctionNodes.builder(Content.class, String.class)
            .name("where")
            .scheduler(Schedulers.from(executor))
            .body((ctx, message) -> Thread.currentThread().getName())
            .build();

    RunResult result;
    try {
      result = run(chain(where.toBuilder().name("copy").build()));
    } finally {
      executor.shutdownNow();
    }

    result.assertCompleted();
    assertThat(result.outputAt("wf@1/copy@1")).isEqualTo("node-scheduler");
  }

  @Test
  public void toBuilder_copy_keepsOnlyTheExplicitSchema() {
    // Arrange
    Schema explicit = Schema.builder().type(Type.Known.OBJECT).build();
    FunctionNode<Order, Order> node =
        FunctionNodes.builder(Order.class, Order.class)
            .name("n")
            .inputSchema(explicit)
            .body((ctx, order) -> order)
            .build();

    // Act
    FunctionNode<Order, Order> copy = node.toBuilder().name("copy").build();

    // Assert: the explicit schema wins over the inferred one in the node and in its copy.
    assertThat(node.inputSchema()).hasValue(explicit);
    assertThat(copy.inputSchema()).hasValue(explicit);
    assertThat(copy.inputSchemaInferred()).isFalse();
    assertThat(copy.outputSchema()).hasValue(ORDER);
  }

  @Test
  public void of_inputWithoutAKeyTheInferredSchemaRequires_failsWithAValidationError() {
    // Arrange: the inferred Order schema requires a quantity, which the input lacks.
    Node makeOrder = emitter("make_order", ImmutableMap.of("id", "a1", "note", "rush"));
    FunctionNode<Order, String> describe =
        FunctionNodes.of(
            "describe",
            Order.class,
            String.class,
            (ctx, order) -> order.id() + " x" + order.quantity());

    // Act
    RunResult result = run(chain(makeOrder, describe));

    // Assert: the port enforces the key the inferred schema requires.
    assertThat(describe.inputSchemaInferred()).isTrue();
    assertThat(describe.inputSchema().orElseThrow().required())
        .hasValue(ImmutableList.of("id", "quantity"));
    assertThat(result.errorMessage("NodeInputValidationException"))
        .isEqualTo(
            "validation error: input of node 'describe' does not match "
                + Order.class.getName()
                + ".");
  }

  @Test
  public void of_recordWithOrWithoutAnOptionalKey_readsTheValueOrEmpty() {
    // Arrange: the inferred Note schema does not require subtitle, so it may arrive without one.
    FunctionNode<Note, String> read =
        FunctionNodes.of(
            "read", Note.class, String.class, (ctx, note) -> String.valueOf(note.subtitle()));
    Node without = emitter("make", ImmutableMap.of("title", "t", "pages", 1));
    Node with = emitter("make", ImmutableMap.of("title", "t", "pages", 1, "subtitle", "s"));

    // Act
    RunResult missing = run(chain(without, read));
    RunResult present = run(chain(with, read));

    // Assert
    missing.assertCompleted();
    present.assertCompleted();
    assertThat(missing.outputAt("wf@1/read@1")).isEqualTo("Optional.empty");
    assertThat(present.outputAt("wf@1/read@1")).isEqualTo("Optional[s]");
  }

  @Test
  public void inputSchema_scalarAndArrayTypes_mapToTheirJsonTypes() {
    // Arrange: as in ADK Kotlin, a long is an INTEGER, unlike in a tool declaration.
    Schema number = typed(Type.Known.NUMBER);
    Schema integerOrNumber = Schema.builder().anyOf(INTEGER, number).build();
    ImmutableMap<Class<?>, Schema> expected =
        ImmutableMap.<Class<?>, Schema>builder()
            .put(String.class, STRING)
            .put(byte[].class, STRING)
            .put(char[].class, STRING)
            .put(String[].class, Schema.builder().type(Type.Known.ARRAY).items(STRING).build())
            .put(boolean.class, typed(Type.Known.BOOLEAN))
            .put(int.class, INTEGER)
            .put(long.class, INTEGER)
            .put(Double.class, number)
            .put(
                Measure.class,
                object(
                    ImmutableMap.of("amount", integerOrNumber, "unit", STRING), "amount", "unit"))
            .buildOrThrow();

    // Act
    ImmutableMap<Class<?>, Schema> actual =
        expected.keySet().stream()
            .collect(toImmutableMap(type -> type, type -> inputSchema(type).orElseThrow()));

    // Assert
    assertThat(actual).isEqualTo(expected);
  }

  @Test
  public void inputSchema_optionalOrNullableProperties_areNullableAndNotRequired() {
    // Act
    Optional<Schema> schema = inputSchema(Note.class);

    // Assert: any annotation named Nullable counts, a type-use one included.
    Schema text = nullable(STRING);
    ImmutableMap<String, Schema> properties =
        ImmutableMap.of(
            "title", STRING, "pages", INTEGER, "subtitle", text, "body", text, "footer", text);
    assertThat(schema).hasValue(object(properties, "title", "pages"));
  }

  @Test
  public void inputSchema_jacksonAnnotations_renameIgnoreAliasOrUnrequireProperties() {
    // Act
    Optional<Schema> schema = inputSchema(Draft.class);
    Optional<Schema> aliased = inputSchema(Aliased.class);
    Optional<Schema> flat = inputSchema(Flat.class);

    // Assert: a primitive marked not required is optional too, as a missing one reads as zero.
    assertThat(schema)
        .hasValue(
            object(
                ImmutableMap.of("section_name", STRING, "content", STRING, "priority", INTEGER),
                "section_name"));
    assertThat(aliased).hasValue(object(ImmutableMap.of("quantity", INTEGER, "qty", INTEGER)));
    assertThat(flat).isEmpty();
  }

  @Test
  public void outputSchema_keysTheMapperAlwaysWrites_areRequiredEvenIfNullOrMarkedNotRequired() {
    // Act
    Optional<Schema> note = outputSchema(Note.class);
    Optional<Schema> draft = outputSchema(Draft.class);

    // Assert
    assertThat(note.orElseThrow().required())
        .hasValue(ImmutableList.of("title", "pages", "subtitle", "body", "footer"));
    assertThat(draft.orElseThrow().required())
        .hasValue(ImmutableList.of("section_name", "content", "priority"));
  }

  @Test
  public void outputSchema_keysTheMapperMayOmit_areNotRequiredAndAConverterTakesAnyValue() {
    // Act
    Optional<Schema> schema = outputSchema(Sparse.class);
    Optional<Schema> counted = outputSchema(Counted.class);
    Optional<Schema> sparseIn = inputSchema(Sparse.class);

    // Assert: an omitted key is never null, but NON_NULL still writes an empty Optional as null.
    // An input port does not need a key the mapper may omit.
    ImmutableMap<String, Schema> properties =
        ImmutableMap.of(
            "text", STRING,
            "count", INTEGER,
            "model", STRING,
            "label", nullable(STRING),
            "code", ANY,
            "plain", STRING);
    assertThat(schema).hasValue(object(properties, "code", "plain"));
    assertThat(sparseIn.orElseThrow().required()).hasValue(ImmutableList.of("code", "plain"));
    assertThat(counted.orElseThrow().required()).hasValue(ImmutableList.of("count", "label"));
    assertThat(counted.orElseThrow().properties().orElseThrow())
        .containsAtLeast("note", STRING, "tag", nullable(STRING));
  }

  @Test
  public void inputSchema_keysTheMapperMayOmitOrNeverWrites_areNotRequired() {
    // Arrange: an inclusion may omit each key of Counted and Lenient, though none can be null or
    // empty, the mapper never writes Login's password or Greeting's name, and required = true
    // binds only an unaliased creator parameter.
    ImmutableMap<Class<?>, ImmutableList<String>> expected =
        ImmutableMap.of(
            Counted.class, ImmutableList.of(),
            Lenient.class, ImmutableList.of(),
            Login.class, ImmutableList.of("user"),
            Greeting.class, ImmutableList.of(),
            MarkedField.class, ImmutableList.of(),
            MarkedSetter.class, ImmutableList.of(),
            AliasedMarked.class, ImmutableList.of());

    // Act
    ImmutableMap<Class<?>, ImmutableList<String>> actual =
        expected.keySet().stream()
            .collect(toImmutableMap(type -> type, FunctionNodeTest::requiredInputKeys));

    // Assert: an input needs only the keys the mapper always writes, which the port enforces.
    assertThat(actual).isEqualTo(expected);
    assertThat(inputSchema(Greeting.class).orElseThrow().properties().orElseThrow())
        .containsKey("name");
    assertThat(outputSchema(Lenient.class).orElseThrow().required())
        .hasValue(ImmutableList.of("id", "count", "order", "status"));
  }

  @Test
  public void of_inputMissingAKey_failsOnlyIfTheInferredSchemaRequiresIt() {
    // Arrange: of these keys, the inferred schemas require only Login's user and Strict's id.
    FunctionNode<Lenient, String> lenient =
        FunctionNodes.of(
            "lenient", Lenient.class, String.class, (ctx, in) -> in.count() + " " + in.order());
    FunctionNode<Login, String> login =
        FunctionNodes.of(
            "login", Login.class, String.class, (ctx, in) -> in.user() + " " + in.password());
    FunctionNode<Greeting, String> greeting =
        FunctionNodes.of("greeting", Greeting.class, String.class, (ctx, in) -> in.text);
    FunctionNode<Strict, String> strict =
        FunctionNodes.of("strict", Strict.class, String.class, (ctx, in) -> in.id());
    FunctionNode<MarkedField, String> markedField =
        FunctionNodes.of("marked_field", MarkedField.class, String.class, (ctx, in) -> in.id);
    FunctionNode<AliasedMarked, Integer> aliased =
        FunctionNodes.of("aliased", AliasedMarked.class, Integer.class, (ctx, in) -> in.q());

    // Act
    RunResult lenientRun = run(chain(emitter("make", ImmutableMap.of()), lenient));
    RunResult loginRun = run(chain(emitter("make", ImmutableMap.of("user", "u")), login));
    RunResult greetingRun = run(chain(emitter("make", ImmutableMap.of()), greeting));
    RunResult strictRun = run(chain(emitter("make", ImmutableMap.of()), strict));
    RunResult markedFieldRun = run(chain(emitter("make", ImmutableMap.of()), markedField));
    RunResult aliasedRun = run(chain(emitter("make", ImmutableMap.of("qty", 7)), aliased));

    // Assert: a key marked required is required even if nullable.
    lenientRun.assertCompleted();
    assertThat(lenientRun.outputAt("wf@1/lenient@1")).isEqualTo("0 null");
    loginRun.assertCompleted();
    assertThat(loginRun.outputAt("wf@1/login@1")).isEqualTo("u null");
    greetingRun.assertCompleted();
    assertThat(greetingRun.outputAt("wf@1/greeting@1")).isEqualTo("hi null");
    markedFieldRun.assertCompleted();
    aliasedRun.assertCompleted();
    assertThat(aliasedRun.outputAt("wf@1/aliased@1")).isEqualTo(7);
    assertThat(strict.inputSchema())
        .hasValue(object(ImmutableMap.of("id", nullable(STRING)), "id"));
    assertThat(strictRun.errorMessage("NodeInputValidationException"))
        .isEqualTo(
            "validation error: input of node 'strict' does not match "
                + Strict.class.getName()
                + ".");
  }

  @Test
  public void schemas_nullableOnAFieldCreatorParameterOrRecordComponent_makeThePropertyNullable() {
    // Act
    Optional<Schema> memo = outputSchema(Memo.class);
    Optional<Schema> signed = inputSchema(Signed.class);
    Optional<Schema> remark = outputSchema(Remark.class);

    // Assert: the getter or accessor the mapper calls is not annotated.
    assertThat(memo).hasValue(object(ImmutableMap.of("note", nullable(STRING)), "note"));
    assertThat(signed).hasValue(object(ImmutableMap.of("name", nullable(STRING))));
    assertThat(remark).hasValue(object(ImmutableMap.of("note", nullable(STRING)), "note"));
  }

  @Test
  public void inputSchema_nestedRecordEnumCollectionAndMap_describeEachLevel() {
    // Act
    Optional<Schema> shipment = inputSchema(Shipment.class);
    Optional<Schema> list = inputSchema(new TypeReference<List<Order>>() {});
    Optional<Schema> set = inputSchema(new TypeReference<Set<Order>>() {});
    Optional<Schema> objects = inputSchema(new TypeReference<List<Object>>() {});

    // Assert
    Schema status = Schema.builder().type(Type.Known.STRING).enum_("OPEN", "SHIPPED").build();
    Schema orders = Schema.builder().type(Type.Known.ARRAY).items(ORDER).build();
    ImmutableMap<String, Schema> properties =
        ImmutableMap.of(
            "status", status, "order", ORDER, "history", orders, "byId", typed(Type.Known.OBJECT));
    assertThat(shipment).hasValue(object(properties, "status", "order", "history", "byId"));
    assertThat(list).hasValue(orders);
    assertThat(set).hasValue(orders);
    assertThat(objects).hasValue(typed(Type.Known.ARRAY));
  }

  @Test
  public void inputSchema_enums_listTheValuesTheMapperWrites() {
    // Act
    Optional<Schema> color = inputSchema(Color.class);
    Optional<Schema> level = inputSchema(Level.class);

    // Assert: an enum written as a number has no string values to list, so it has no schema.
    assertThat(color)
        .hasValue(Schema.builder().type(Type.Known.STRING).enum_("red", "dark-blue").build());
    assertThat(level).isEmpty();
  }

  @Test
  public void outputSchema_propertiesOfNoFixedJsonType_takeAnyValue() {
    // Act
    Optional<Schema> irregular = outputSchema(Irregular.class);
    Optional<Schema> pair = outputSchema(Pair.class);

    // Assert: each property takes any value, but a list whose elements carry type ids is a list.
    ImmutableMap<String, Schema> properties =
        ImmutableMap.<String, Schema>builder()
            .put("id", ANY)
            .put("codes", ANY)
            .put("count", ANY)
            .put("typed", ANY)
            .put("typedOrders", typed(Type.Known.ARRAY))
            .put("byId", ANY)
            .put("tagged", ANY)
            .put("catchall", ANY)
            .put("twoCatchalls", ANY)
            .put("flat", ANY)
            .put("pair", ANY)
            .put("ref", ANY)
            .put("pet", ANY)
            .put("level", ANY)
            .put("at", ANY)
            .put("raw", ANY)
            .put("pets", typed(Type.Known.ARRAY))
            .buildOrThrow();
    assertThat(irregular).hasValue(object(properties, properties.keySet().toArray(String[]::new)));
    assertThat(pair).isEmpty();
  }

  @Test
  public void schemas_bigIntegerBigDecimalAndNumber_areThePreciseNumberSchemas() {
    // Arrange
    Schema integer = typed(Type.Known.INTEGER);
    Schema number = typed(Type.Known.NUMBER);
    Schema integerOrNumber = Schema.builder().anyOf(integer, number).build();

    // Act / Assert: a BigDecimal reads any number exactly but writes a decimal.
    assertThat(inputSchema(BigInteger.class)).hasValue(integer);
    assertThat(outputSchema(BigInteger.class)).hasValue(integer);
    assertThat(inputSchema(BigDecimal.class)).hasValue(integerOrNumber);
    assertThat(outputSchema(BigDecimal.class)).hasValue(number);
    assertThat(inputSchema(Price.class))
        .hasValue(object(ImmutableMap.of("amount", integerOrNumber), "amount"));
    assertThat(outputSchema(Price.class))
        .hasValue(object(ImmutableMap.of("amount", integerOrNumber), "amount"));
  }

  @Test
  public void inputSchema_recursiveTypes_areEmptyUnlikeNestedGenerics() {
    // Act
    Optional<Schema> tree = inputSchema(TreeNode.class);
    Optional<Schema> box = inputSchema(new TypeReference<Box<Box<Integer>>>() {});

    // Assert: the Box<Integer> inside a Box<Box<Integer>> is another type, not a cycle.
    Schema intBox = object(ImmutableMap.of("item", INTEGER), "item");
    assertThat(tree).isEmpty();
    assertThat(box).hasValue(object(ImmutableMap.of("item", intBox), "item"));
  }

  @Test
  public void of_contentPorts_inferContentsSchemaForBothPorts() {
    // Act
    FunctionNode<Content, Content> node =
        FunctionNodes.of("n", Content.class, Content.class, (ctx, content) -> content);

    // Assert: a returned Content is the output in its JSON form, which omits an unset key.
    for (Schema schema :
        ImmutableList.of(node.inputSchema().orElseThrow(), node.outputSchema().orElseThrow())) {
      assertThat(schema.type()).hasValue(new Type(Type.Known.OBJECT));
      assertThat(schema.properties().orElseThrow()).containsEntry("role", STRING);
      assertThat(schema.properties().orElseThrow().keySet()).containsExactly("parts", "role");
      assertThat(schema.required()).isEmpty();
    }
    assertThat(node.inputSchemaInferred()).isTrue();
  }

  @Test
  public void of_eventAndObjectPorts_inferASchemaOnlyForAnEventInput() {
    // Act
    FunctionNode<Event, Event> node =
        FunctionNodes.of("n", Event.class, Event.class, (ctx, event) -> event);
    Optional<Schema> object = inputSchema(Object.class);

    // Assert: an Event reads every key as optional, a returned Event is sent as it is, and an
    // Object takes any JSON value.
    Schema input = node.inputSchema().orElseThrow();
    assertThat(input.properties().orElseThrow()).containsEntry("author", STRING);
    assertThat(input.required()).isEmpty();
    assertThat(node.inputSchemaInferred()).isTrue();
    assertThat(node.outputSchema()).isEmpty();
    assertThat(object).isEmpty();
  }

  @Test
  public void build_recordIntoAClosedRecordThatLacksOneOfItsKeys_failsNamingBothSchemasAndTheFix() {
    // Arrange: the inferred BasicOrder schema takes no note.
    FunctionNode<Content, FullOrder> full = fullOrder();
    FunctionNode<BasicOrder, String> basic =
        FunctionNodes.of("basic", BasicOrder.class, String.class, (ctx, order) -> order.id());

    // Act
    WorkflowConfigurationException error =
        assertThrows(WorkflowConfigurationException.class, () -> chain(full, basic));

    // Assert
    assertThat(error)
        .hasMessageThat()
        .isEqualTo(
            "Schema mismatch on edge full -> basic. Output schema "
                + full.outputSchema().get().toJson()
                + " does not fit input schema "
                + basic.inputSchema().get().toJson()
                + ". The port's type, which the input schema was inferred from, does not read these"
                + " keys: note. To accept them, set inputSchema on the builder or read the objects"
                + " as Maps; if a derived getter of full's output writes one, mark it"
                + " @JsonIgnore.");
  }

  @Test
  public void build_recordIntoAClosedRecordWithAnOptionalKeyItLacks_buildsAndRuns() {
    // Arrange: the inferred OrderWithOptionalNote schema lists a note it does not require.
    FunctionNode<Content, BasicOrder> basic =
        FunctionNodes.of(
            "basic", Content.class, BasicOrder.class, (ctx, m) -> new BasicOrder("a1", 9.5));
    FunctionNode<OrderWithOptionalNote, String> noted =
        FunctionNodes.of(
            "noted",
            OrderWithOptionalNote.class,
            String.class,
            (ctx, order) -> order.id() + ":" + order.note());

    // Act
    RunResult result = run(chain(basic, noted));

    // Assert
    result.assertCompleted();
    assertThat(result.outputAt("wf@1/noted@1")).isEqualTo("a1:null");
  }

  @Test
  public void build_listOfRecordsIntoAListOfClosedRecords_hintsAtMapsThatThenBuild() {
    // Arrange: the inferred BasicOrder items take no note; map items take any key.
    FunctionNode<Content, List<FullOrder>> fulls = fullOrders();
    FunctionNode<List<BasicOrder>, Integer> basics =
        FunctionNodes.of(
            "basics",
            new TypeReference<List<BasicOrder>>() {},
            Integer.class,
            (ctx, l) -> l.size());
    FunctionNode<List<Map<String, Object>>, Object> maps =
        FunctionNodes.of(
            "maps",
            new TypeReference<List<Map<String, Object>>>() {},
            Object.class,
            (ctx, l) -> l.get(0).get("note"));

    // Act
    WorkflowConfigurationException error =
        assertThrows(WorkflowConfigurationException.class, () -> chain(fulls, basics));
    RunResult result = run(chain(fulls, maps));

    // Assert
    assertThat(error)
        .hasMessageThat()
        .contains("does not read these keys: note. To accept them, set inputSchema");
    result.assertCompleted();
    assertThat(result.outputAt("wf@1/maps@1")).isEqualTo("rush");
  }

  @Test
  public void build_recordIntoAHandWrittenSchema_admitsKeysItDoesNotList() {
    // Arrange: a schema set on the builder is open, unlike an inferred one.
    FunctionNode<BasicOrder, String> basic =
        FunctionNodes.builder(BasicOrder.class, String.class)
            .name("basic")
            .inputSchema(object(ImmutableMap.of("id", STRING), "id"))
            .body((ctx, order) -> order.id())
            .build();

    // Act
    RunResult result = run(chain(fullOrder(), basic));

    // Assert
    result.assertCompleted();
    assertThat(result.outputAt("wf@1/basic@1")).isEqualTo("a1");
  }

  @Test
  public void build_untypedEnumOfADigitIntoAnIntegerPort_buildsAndRuns() {
    // Arrange: "1" in an untyped enum also spells the number 1.
    FunctionNode<Integer, Integer> increment =
        FunctionNodes.of("increment", Integer.class, Integer.class, (ctx, n) -> n + 1);

    // Act
    RunResult result = run(chain(untypedEnumNode("1"), increment));

    // Assert
    result.assertCompleted();
    assertThat(result.outputAt("wf@1/increment@1")).isEqualTo(2);
  }

  @Test
  public void build_untypedEnumOfAWholeNumberInExponentFormIntoAnIntegerPort_buildsAndRuns() {
    // Arrange: an integer port reads "1e2" as 100.
    FunctionNode<Integer, Integer> increment =
        FunctionNodes.of("increment", Integer.class, Integer.class, (ctx, n) -> n + 1);

    // Act
    RunResult result = run(chain(untypedEnumNode("1e2"), increment));

    // Assert
    result.assertCompleted();
    assertThat(result.outputAt("wf@1/increment@1")).isEqualTo(101);
  }

  @Test
  public void build_wholeNumberPortIntoADoublePort_failsButIntegerIntoLongBuilds() {
    // Act: a NUMBER input takes no INTEGER output, which could pass a long a double cannot hold.
    WorkflowConfigurationException longIntoDouble =
        assertThrows(
            WorkflowConfigurationException.class, () -> chain(constant(Long.class, 3L), halving()));
    WorkflowConfigurationException integerIntoDouble =
        assertThrows(
            WorkflowConfigurationException.class,
            () -> chain(constant(Integer.class, 3), halving()));
    WorkflowConfigurationException doubleIntoInteger =
        assertThrows(
            WorkflowConfigurationException.class,
            () ->
                chain(
                    constant(Double.class, 2.5),
                    FunctionNodes.of("half", Integer.class, Integer.class, (ctx, n) -> n / 2)));
    RunResult integerIntoLong =
        run(
            chain(
                constant(Integer.class, 3),
                FunctionNodes.of("half", Long.class, Long.class, (ctx, n) -> n / 2)));

    // Assert
    assertThat(longIntoDouble)
        .hasMessageThat()
        .startsWith("Schema mismatch on edge count -> half.");
    assertThat(integerIntoDouble)
        .hasMessageThat()
        .startsWith("Schema mismatch on edge count -> half.");
    assertThat(doubleIntoInteger)
        .hasMessageThat()
        .startsWith("Schema mismatch on edge count -> half.");
    integerIntoLong.assertCompleted();
    assertThat(integerIntoLong.outputAt("wf@1/half@1")).isEqualTo(1);
  }

  @Test
  public void build_untypedEnumOfNumberTextIntoADoublePort_buildsButOfAWordFails() {
    // Arrange: "1.0" spells a whole number, which an untyped enum may feed to a NUMBER port, as in
    // ADK Kotlin.
    FunctionNode<Content, String> ratios =
        FunctionNodes.builder(Content.class, String.class)
            .name("constant")
            .outputSchema(Schema.builder().enum_("0.5", "1.0", "1.5").build())
            .body((ctx, message) -> "1.0")
            .build();

    // Act
    RunResult numbers = run(chain(ratios, halving()));
    WorkflowConfigurationException word =
        assertThrows(
            WorkflowConfigurationException.class, () -> chain(untypedEnumNode("abc"), halving()));

    // Assert
    numbers.assertCompleted();
    assertThat(numbers.outputAt("wf@1/half@1")).isEqualTo(0.5);
    assertThat(word).hasMessageThat().startsWith("Schema mismatch on edge constant -> half.");
  }

  @Test
  public void build_wholeNumberPortIntoABigDecimalPort_buildsAndKeepsEveryDigit() {
    // Arrange: a BigDecimal holds every whole number exactly, unlike a double.
    long pastTheDoubles = 9007199254740993L;

    // Act
    RunResult fromLong = run(chain(constant(Long.class, pastTheDoubles), plainDecimal()));
    RunResult fromMaxLong = run(chain(constant(Long.class, Long.MAX_VALUE), plainDecimal()));
    RunResult fromBigInteger =
        run(chain(constant(BigInteger.class, BigInteger.valueOf(Long.MAX_VALUE)), plainDecimal()));
    RunResult fromDouble = run(chain(constant(Double.class, 2.5), plainDecimal()));

    // Assert
    assertThat(fromDouble.outputAt("wf@1/plain@1")).isEqualTo("2.5");
    assertThat(fromLong.outputAt("wf@1/plain@1")).isEqualTo("9007199254740993");
    assertThat(fromMaxLong.outputAt("wf@1/plain@1")).isEqualTo("9223372036854775807");
    assertThat(fromBigInteger.outputAt("wf@1/plain@1")).isEqualTo("9223372036854775807");
  }

  @Test
  public void build_bigNumberPorts_connectOnlyToTheirNumberKind() {
    // Act: a BigInteger is an INTEGER and a BigDecimal writes a NUMBER.
    WorkflowConfigurationException bigIntegerIntoDouble =
        assertThrows(
            WorkflowConfigurationException.class,
            () -> chain(constant(BigInteger.class, BigInteger.TEN), halving()));
    WorkflowConfigurationException bigDecimalIntoInteger =
        assertThrows(
            WorkflowConfigurationException.class,
            () -> chain(constant(BigDecimal.class, BigDecimal.TEN), describing(Integer.class)));
    WorkflowConfigurationException bigDecimalIntoLong =
        assertThrows(
            WorkflowConfigurationException.class,
            () -> chain(constant(BigDecimal.class, BigDecimal.TEN), describing(Long.class)));
    WorkflowConfigurationException stringIntoBigDecimal =
        assertThrows(
            WorkflowConfigurationException.class,
            () -> chain(constant(String.class, "10"), plainDecimal()));
    RunResult bigDecimalIntoDouble =
        run(
            chain(
                constant(BigDecimal.class, new BigDecimal("9007199254740993")),
                describing(Double.class)));
    RunResult bigIntegerIntoInteger =
        run(chain(constant(BigInteger.class, BigInteger.TEN), describing(Integer.class)));
    RunResult pastTheIntRange =
        run(
            chain(
                constant(BigInteger.class, BigInteger.valueOf(Integer.MAX_VALUE + 1L)),
                describing(Integer.class)));

    // Assert
    assertThat(bigIntegerIntoDouble)
        .hasMessageThat()
        .startsWith("Schema mismatch on edge count -> half.");
    assertThat(bigDecimalIntoInteger)
        .hasMessageThat()
        .startsWith("Schema mismatch on edge count -> read.");
    assertThat(bigDecimalIntoLong)
        .hasMessageThat()
        .startsWith("Schema mismatch on edge count -> read.");
    assertThat(stringIntoBigDecimal)
        .hasMessageThat()
        .startsWith("Schema mismatch on edge count -> plain.");
    // The nearest double.
    assertThat(bigDecimalIntoDouble.outputAt("wf@1/read@1"))
        .isEqualTo("Double:9.007199254740992E15");
    assertThat(bigIntegerIntoInteger.outputAt("wf@1/read@1")).isEqualTo("Integer:10");
    assertThat(pastTheIntRange.errorMessage("NodeInputValidationException"))
        .isEqualTo("validation error: input of node 'read' does not match java.lang.Integer.");
  }

  @Test
  public void build_untypedEnumOfAFractionIntoAnIntegerPort_fails() {
    // Arrange
    FunctionNode<Content, String> half = untypedEnumNode("2.5");
    FunctionNode<Integer, Integer> increment =
        FunctionNodes.of("increment", Integer.class, Integer.class, (ctx, n) -> n + 1);

    // Act
    WorkflowConfigurationException error =
        assertThrows(WorkflowConfigurationException.class, () -> chain(half, increment));

    // Assert
    assertThat(error).hasMessageThat().startsWith("Schema mismatch on edge constant -> increment.");
  }

  @Test
  public void build_untypedEnumOfADigitIntoAStringPort_fails() {
    // Arrange
    FunctionNode<Content, String> one = untypedEnumNode("1");
    FunctionNode<String, String> shout =
        FunctionNodes.of("shout", String.class, String.class, (ctx, text) -> text + "!");

    // Act
    WorkflowConfigurationException error =
        assertThrows(WorkflowConfigurationException.class, () -> chain(one, shout));

    // Assert
    assertThat(error).hasMessageThat().startsWith("Schema mismatch on edge constant -> shout.");
  }

  @Test
  public void build_untypedEnumOfJsonObjectTextIntoAStringPort_fails() {
    // Arrange: "{}" also spells a JSON object, which a String port does not take.
    FunctionNode<Content, String> object = untypedEnumNode("{}");
    FunctionNode<String, String> shout =
        FunctionNodes.of("shout", String.class, String.class, (ctx, text) -> text + "!");

    // Act
    WorkflowConfigurationException error =
        assertThrows(WorkflowConfigurationException.class, () -> chain(object, shout));

    // Assert
    assertThat(error).hasMessageThat().startsWith("Schema mismatch on edge constant -> shout.");
  }

  @Test
  public void build_integerIntoANullableIntegerSchema_buildsAndRuns() {
    // Arrange
    FunctionNode<Content, Integer> three =
        FunctionNodes.of("three", Content.class, Integer.class, (ctx, message) -> 3);
    FunctionNode<Integer, Integer> increment =
        FunctionNodes.builder(Integer.class, Integer.class)
            .name("increment")
            .inputSchema(nullable(INTEGER))
            .body((ctx, n) -> n + 1)
            .build();

    // Act
    RunResult result = run(chain(three, increment));

    // Assert
    result.assertCompleted();
    assertThat(result.outputAt("wf@1/increment@1")).isEqualTo(4);
  }

  @Test
  public void build_contentIntoAStringPort_fails() {
    // Arrange: a returned Content is the output in its JSON form, an object.
    FunctionNode<Content, Content> reply = reply();
    FunctionNode<String, String> shout =
        FunctionNodes.of("shout", String.class, String.class, (ctx, text) -> text);

    // Act
    WorkflowConfigurationException error =
        assertThrows(WorkflowConfigurationException.class, () -> chain(reply, shout));

    // Assert: the keys are not the cause, so the message suggests no way to accept them.
    assertThat(error).hasMessageThat().startsWith("Schema mismatch on edge reply -> shout.");
    assertThat(error).hasMessageThat().doesNotContain("does not read");
  }

  @Test
  public void build_recordIntoAnEventOrGenaiPort_failsWithoutSuggestingABuilderSchema() {
    // Arrange: these ports reject a FullOrder's other keys at run time, whatever their schema.
    FunctionNode<Content, FullOrder> full = fullOrder();
    FunctionNode<Content, String> read =
        FunctionNodes.of("read", Content.class, String.class, (ctx, content) -> content.text());
    FunctionNode<Event, String> author =
        FunctionNodes.of("author", Event.class, String.class, (ctx, event) -> event.author());
    FunctionNode<Part, String> part =
        FunctionNodes.of("part", Part.class, String.class, (ctx, p) -> p.text().orElse(""));

    // Act
    WorkflowConfigurationException intoContent =
        assertThrows(WorkflowConfigurationException.class, () -> chain(full, read));
    WorkflowConfigurationException intoEvent =
        assertThrows(WorkflowConfigurationException.class, () -> chain(full, author));
    WorkflowConfigurationException intoPart =
        assertThrows(WorkflowConfigurationException.class, () -> chain(full, part));

    // Assert
    assertThat(intoContent).hasMessageThat().startsWith("Schema mismatch on edge full -> read.");
    assertThat(intoContent).hasMessageThat().doesNotContain("inputSchema on the builder");
    assertThat(intoEvent).hasMessageThat().startsWith("Schema mismatch on edge full -> author.");
    assertThat(intoEvent).hasMessageThat().doesNotContain("inputSchema on the builder");
    assertThat(intoPart).hasMessageThat().startsWith("Schema mismatch on edge full -> part.");
    assertThat(intoPart).hasMessageThat().doesNotContain("inputSchema on the builder");
  }

  @Test
  public void build_contentIntoContentOrObjectPorts_buildsAndRuns() {
    // Arrange
    FunctionNode<Content, String> read =
        FunctionNodes.of("read", Content.class, String.class, (ctx, content) -> content.text());
    FunctionNode<Object, String> any =
        FunctionNodes.of("any", Object.class, String.class, (ctx, value) -> "ok");

    // Act
    RunResult intoContent = run(chain(reply(), read));
    RunResult intoObject = run(chain(reply(), any));

    // Assert
    intoContent.assertCompleted();
    intoObject.assertCompleted();
    assertThat(intoContent.outputAt("wf@1/read@1")).isEqualTo("hi");
    assertThat(intoObject.outputAt("wf@1/any@1")).isEqualTo("ok");
  }

  @Test
  public void build_contentPortWithAnExplicitSchema_checksTheEdgeAgainstItsContentSchema() {
    // Arrange: an explicit schema on a Content port describes the message's text.
    FunctionNode<Content, String> text =
        FunctionNodes.builder(Content.class, String.class)
            .name("text")
            .inputSchema(STRING)
            .body((ctx, content) -> content.text())
            .build();
    FunctionNode<Content, FullOrder> full = fullOrder();

    // Act
    RunResult result = run(chain(reply(), text));
    WorkflowConfigurationException error =
        assertThrows(WorkflowConfigurationException.class, () -> chain(full, text));

    // Assert
    result.assertCompleted();
    assertThat(result.outputAt("wf@1/text@1")).isEqualTo("hi");
    assertThat(error).hasMessageThat().startsWith("Schema mismatch on edge full -> text.");
  }

  @Test
  public void builder_inputSchema_readsTheInputBeforeThePortDoes() {
    // Arrange
    FunctionNode<Order, Integer> quantity =
        FunctionNodes.builder(Order.class, Integer.class)
            .name("quantity")
            .inputSchema(object(ImmutableMap.of("quantity", INTEGER)))
            .body((ctx, order) -> order.quantity())
            .build();

    // Act
    RunResult quoted =
        run(chain(emitter("make", ImmutableMap.of("id", "a1", "quantity", "3")), quantity));
    RunResult words =
        run(chain(emitter("make", ImmutableMap.of("id", "a1", "quantity", "three")), quantity));

    // Assert
    quoted.assertCompleted();
    assertThat(quoted.outputAt("wf@1/quantity@1")).isEqualTo(3);
    assertThat(words.errorMessage("NodeInputValidationException"))
        .isEqualTo(
            "validation error: input of node 'quantity' does not match its schema: 'quantity' is"
                + " not an integer");
  }

  @Test
  public void builder_inputSchema_takesTheInputsThePortReadsWithoutIt() {
    // Arrange: neither JSON nor of the port's type, each input is read by its port.
    FunctionNode<Order, Integer> quantity =
        FunctionNodes.builder(Order.class, Integer.class)
            .name("read")
            .inputSchema(object(ImmutableMap.of("quantity", INTEGER)))
            .body((ctx, order) -> order.quantity())
            .build();
    FunctionNode<String, String> text =
        FunctionNodes.builder(String.class, String.class)
            .name("read")
            .inputSchema(STRING)
            .body((ctx, value) -> value)
            .build();
    FunctionNode<List<String>, String> joined =
        FunctionNodes.builder(new TypeReference<List<String>>() {}, String.class)
            .name("read")
            .inputSchema(Schema.builder().type(Type.Known.ARRAY).items(STRING).build())
            .body((ctx, items) -> String.join(",", items))
            .build();
    Object record = new Invoice("a1", 3);
    Object strings = new String[] {"a", "b"};

    // Act
    List<@Nullable Object> withSchema =
        Arrays.asList(
            readWith(record, quantity), readWith(Color.RED, text), readWith(strings, joined));
    List<@Nullable Object> withoutSchema =
        Arrays.asList(
            readWith(record, quantity.toBuilder().inputSchema(null).build()),
            readWith(Color.RED, text.toBuilder().inputSchema(null).build()),
            readWith(strings, joined.toBuilder().inputSchema(null).build()));

    // Assert
    assertThat(withSchema).containsExactly(3, "red", "a,b").inOrder();
    assertThat(withoutSchema).isEqualTo(withSchema);
  }

  @Test
  public void builder_inputSchema_recordWhoseJsonFormDoesNotFit_failsWithOneValidationError() {
    // Arrange
    FunctionNode<Order, Integer> quantity =
        FunctionNodes.builder(Order.class, Integer.class)
            .name("quantity")
            .inputSchema(object(ImmutableMap.of("quantity", INTEGER)))
            .body((ctx, order) -> order.quantity())
            .build();

    // Act
    RunResult result = run(chain(emitter("make", new Stock("a1", "three")), quantity));

    // Assert
    assertThat(result.errorMessage("NodeInputValidationException"))
        .isEqualTo(
            "validation error: input of node 'quantity' does not match "
                + Order.class.getName()
                + ".");
  }

  @Test
  public void builder_inputSchemaOnAVoidPort_checksTheJsonFormOfARecordOrEnumInput() {
    // Arrange
    FunctionNode<Void, String> ignoring =
        FunctionNodes.builder(Void.class, String.class)
            .name("read")
            .inputSchema(object(ImmutableMap.of("quantity", INTEGER)))
            .body((ctx, unused) -> "ran")
            .build();
    FunctionNode<Void, String> ignoringColor =
        ignoring.toBuilder().inputSchema(STRING.toBuilder().enum_("red").build()).build();

    // Act
    List<@Nullable Object> outputs =
        Arrays.asList(
            readWith(new Invoice("a1", 3), ignoring),
            readWith(new Stock("a1", "three"), ignoring),
            readWith(Color.RED, ignoringColor),
            readWith(Color.BLUE, ignoringColor));
    RunResult child = run(chain(handing(new Invoice("a1", 3), ignoring)));

    // Assert
    assertThat(outputs).containsExactly("ran", "fails", "ran", "fails").inOrder();
    child.assertCompleted();
    assertThat(child.outputAt("wf@1/parent@1/read@1")).isEqualTo("ran");
  }

  @Test
  public void builder_inputSchemaOnAnObjectOrVoidPort_readsAMessageBesideAnEnumAsTheSchemaSays() {
    // Arrange
    Schema textAndColor = object(ImmutableMap.of("msg", STRING, "color", STRING));
    FunctionNode<Object, Object> echo =
        FunctionNodes.builder(Object.class, Object.class)
            .name("read")
            .inputSchema(textAndColor)
            .body((ctx, value) -> value)
            .build();
    FunctionNode<Void, String> ignoring =
        FunctionNodes.builder(Void.class, String.class)
            .name("read")
            .inputSchema(textAndColor)
            .body((ctx, unused) -> "ran")
            .build();
    Object input =
        ImmutableMap.of("msg", Content.fromParts(Part.fromText("hi")), "color", Color.RED);

    // Act
    List<@Nullable Object> outputs =
        Arrays.asList(readWith(input, echo), readWith(input, ignoring));

    // Assert
    assertThat(outputs)
        .containsExactly(ImmutableMap.of("msg", "hi", "color", "red"), "ran")
        .inOrder();
  }

  @Test
  public void builder_inputSchema_checksAnInputThePortReadsAsNullAgainstItsNullability() {
    // Arrange
    FunctionNode<String, String> text =
        FunctionNodes.builder(String.class, String.class)
            .name("read")
            .inputSchema(STRING)
            .body((ctx, value) -> String.valueOf(value))
            .build();
    FunctionNode<String, String> nullableText =
        text.toBuilder().inputSchema(STRING.toBuilder().nullable(true).build()).build();

    // Act
    List<@Nullable Object> outputs =
        Arrays.asList(
            readWith(Optional.empty(), text),
            readWith(JsonNodeFactory.instance.nullNode(), text),
            readWith(Optional.empty(), nullableText),
            readWith(JsonNodeFactory.instance.nullNode(), nullableText));

    // Assert
    assertThat(outputs).containsExactly("fails", "fails", "null", "null").inOrder();
  }

  @Test
  public void builder_inputSchema_leavesAMissingInputUnchecked() {
    // Arrange: the schema does not take null, and the predecessor has no output.
    FunctionNode<String, String> text =
        FunctionNodes.builder(String.class, String.class)
            .name("read")
            .inputSchema(STRING)
            .body((ctx, value) -> String.valueOf(value))
            .build();

    // Act
    RunResult result = run(chain(TestNode.of("make"), text));

    // Assert
    result.assertCompleted();
    assertThat(result.outputAt("wf@1/read@1")).isEqualTo("null");
  }

  @Test
  public void builder_inputSchema_rejectsAnEventInputAndARecordForAnEventPort() {
    // Arrange
    FunctionNode<Object, String> anything =
        FunctionNodes.builder(Object.class, String.class)
            .name("child")
            .inputSchema(typed(Type.Known.OBJECT))
            .body((ctx, value) -> "ran")
            .build();
    FunctionNode<Event, String> eventPort =
        FunctionNodes.builder(Event.class, String.class)
            .name("child")
            .inputSchema(typed(Type.Known.OBJECT))
            .body((ctx, event) -> "ran")
            .build();
    Event event = Event.builder().id("e1").author("someone").build();

    // Act
    RunResult eventIntoObject = run(chain(handing(event, anything)));
    RunResult recordIntoEvent = run(chain(handing(new Invoice("a1", 3), eventPort)));

    // Assert
    String notAnObject =
        "validation error: input of node 'child' does not match its schema: the value is not an"
            + " object";
    assertThat(eventIntoObject.errorMessage("NodeInputValidationException")).isEqualTo(notAnObject);
    // The record is checked in JSON form, which the Event port then cannot read.
    assertThat(recordIntoEvent.errorMessage("NodeInputValidationException"))
        .isEqualTo(
            "validation error: input of node 'child' does not match com.google.adk.events.Event.");
  }

  @Test
  public void builder_inputSchema_inputWithoutAJsonForm_failsWithOneValidationError() {
    // Arrange
    FunctionNode<BasicOrder, String> order =
        FunctionNodes.builder(BasicOrder.class, String.class)
            .name("order")
            .inputSchema(object(ImmutableMap.of("id", STRING)))
            .body((ctx, value) -> value.id())
            .build();

    // Act
    RunResult result = run(chain(emitter("make", new BasicOrder("a1", Double.NaN)), order));

    // Assert
    assertThat(result.errorMessage("NodeInputValidationException"))
        .isEqualTo(
            "validation error: input of node 'order' holds a NaN or infinite number, which JSON"
                + " lacks.");
  }

  @Test
  public void builder_inputSchemaOnAContentPort_checksTheTextAndHandsOnTheMessage() {
    // Arrange
    FunctionNode<Content, String> answer =
        FunctionNodes.builder(Content.class, String.class)
            .name("answer")
            .inputSchema(STRING.toBuilder().enum_("yes", "no").build())
            .body((ctx, message) -> message.text())
            .build();

    // Act
    RunResult yes = runOn(chain(answer), "yes");
    RunResult maybe = runOn(chain(answer), "maybe");

    // Assert
    yes.assertCompleted();
    assertThat(yes.outputAt("wf@1/answer@1")).isEqualTo("yes");
    assertThat(maybe.errorMessage("NodeInputValidationException"))
        .isEqualTo(
            "validation error: input of node 'answer' does not match its schema: the value is not"
                + " one of the schema's enum values");
  }

  @Test
  public void of_inferredInputSchema_isNotCheckedAtRunTime() {
    // Arrange: the inferred Order schema rejects a null id, which the port reads.
    Map<String, @Nullable Object> withoutId = new HashMap<>();
    withoutId.put("id", null);
    withoutId.put("quantity", 3);
    FunctionNode<Order, String> describe =
        FunctionNodes.of(
            "describe",
            Order.class,
            String.class,
            (ctx, order) -> order.id() + " x" + order.quantity());

    // Act
    RunResult result = run(chain(emitter("make", withoutId), describe));

    // Assert
    result.assertCompleted();
    assertThat(result.outputAt("wf@1/describe@1")).isEqualTo("null x3");
  }

  @Test
  public void builder_outputSchema_handsOnTheOutputAsItReadsIt() {
    // Arrange
    FunctionNode<Content, Map<String, String>> count =
        FunctionNodes.builder(Content.class, new TypeReference<Map<String, String>>() {})
            .name("count")
            .outputSchema(object(ImmutableMap.of("count", INTEGER)))
            .body((ctx, message) -> ImmutableMap.of("count", "3"))
            .build();

    // Act
    RunResult result = run(chain(count));

    // Assert
    result.assertCompleted();
    assertThat(result.outputAt("wf@1/count@1")).isEqualTo(ImmutableMap.of("count", 3));
  }

  @Test
  public void builder_outputSchema_checksTheOutputOfAUseAsOutputChild() {
    // Arrange
    Schema colors = STRING.toBuilder().enum_("red", "green").build();
    FunctionNode<Content, String> red =
        delegating(String.class, "red").toBuilder().outputSchema(colors).build();
    FunctionNode<Content, String> blue =
        delegating(String.class, "blue").toBuilder().outputSchema(colors).build();

    // Act
    RunResult kept = run(chain(red));
    RunResult rejected = run(chain(blue));

    // Assert
    kept.assertCompleted();
    assertThat(kept.outputAt("wf@1/router@1/child@1")).isEqualTo("red");
    assertThat(rejected.errorMessage("IllegalArgumentException"))
        .isEqualTo(
            "validation error: output of node 'router' does not match its schema: the value is not"
                + " one of the schema's enum values");
  }

  @Test
  public void builder_inputSchemaOnAMapPort_handsOnTheConvertedInputAsAStoredSessionReadsIt() {
    // Arrange
    List<Map<String, Object>> inputs = new CopyOnWriteArrayList<>();
    FunctionNode<Map<String, Object>, String> count =
        FunctionNodes.builder(new TypeReference<Map<String, Object>>() {}, String.class)
            .name("count")
            .inputSchema(object(ImmutableMap.of("count", INTEGER)))
            .body((ctx, input) -> {
              inputs.add(input);
              return "done";
            })
            .build();
    ImmutableMap<String, String> quoted = ImmutableMap.of("count", "3");

    // Act
    RunResult inGraph = run(chain(emitter("make", quoted), count));
    RunResult asChild = run(chain(handing(quoted, count)));

    // Assert
    inGraph.assertCompleted();
    asChild.assertCompleted();
    // An Integer 3, as a stored session reads it back; a map holding a Long 3 is not equal.
    assertThat(inputs).containsExactly(ImmutableMap.of("count", 3), ImmutableMap.of("count", 3));
    assertThrows(UnsupportedOperationException.class, () -> inputs.get(0).put("count", 4));
    assertThrows(UnsupportedOperationException.class, () -> inputs.get(1).put("count", 4));
  }

  @Test
  public void builder_outputSchema_convertsTheOutputOfAUseAsOutputChild() {
    // Arrange
    FunctionNode<Content, Object> router =
        delegating(Object.class, ImmutableMap.of("count", "3")).toBuilder()
            .outputSchema(object(ImmutableMap.of("count", INTEGER)))
            .build();

    // Act
    RunResult result = run(chain(router));

    // Assert
    result.assertCompleted();
    assertThat(result.outputAt("wf@1/router@1")).isEqualTo(ImmutableMap.of("count", 3));
  }

  @Test
  public void builder_outputSchema_leavesARejectedRunsOutputUnchecked() {
    // Arrange
    AtomicInteger runs = new AtomicInteger();
    FunctionNode<Content, String> transfer =
        transfer(runs).requireConfirmation(true).outputSchema(STRING).build();
    WorkflowSession session = new WorkflowSession(chain(transfer, captureInput("reply")));
    session.advance(go());

    // Act
    ImmutableList<Event> events = session.turn(confirmation(TRANSFER_CONFIRMATION, false));

    // Assert
    assertThat(replyInput(events)).isEqualTo(REJECTED);
    assertThat(runs.get()).isEqualTo(0);
  }

  @Test
  public void builder_outputSchema_handsOnTheSameUnmodifiableOutputLiveAndFromAStoredSession() {
    // Arrange
    FunctionNode<Content, Map<String, String>> count =
        FunctionNodes.builder(Content.class, new TypeReference<Map<String, String>>() {})
            .name("count")
            .outputSchema(object(ImmutableMap.of("count", INTEGER)))
            .body((ctx, message) -> ImmutableMap.of("count", "3"))
            .build();
    AtomicReference<Map<String, Object>> live = new AtomicReference<>();
    FunctionNode<Map<String, Object>, String> mutate =
        FunctionNodes.of(
            "mutate",
            new TypeReference<Map<String, Object>>() {},
            String.class,
            (ctx, input) -> {
              live.set(new HashMap<>(input));
              try {
                input.put("count", 4);
                return "modified";
              } catch (UnsupportedOperationException e) {
                return "unmodifiable";
              }
            });
    Node ask = longRunningAsk("ask", "ask_1");
    JoinNode join = JoinNode.builder().name("join").build();
    Workflow workflow =
        Workflow.builder()
            .name("wf")
            .edges(
                new Edge(Start.INSTANCE, count),
                new Edge(Start.INSTANCE, ask),
                new Edge(count, mutate),
                new Edge(count, join),
                new Edge(mutate, join),
                new Edge(ask, join),
                new Edge(join, captureInput("reply")))
            .build();
    WorkflowSession session = new WorkflowSession(workflow, new JsonSessionService());
    session.advance(go());

    // Act: the join reads the count from the stored session.
    ImmutableList<Event> resumed = session.turn(answer("ask_1", ImmutableMap.of("v", 1)));

    // Assert: the successor got the live output, the join the stored one.
    assertThat(live.get()).isEqualTo(ImmutableMap.of("count", 3));
    assertThat(replyInput(resumed))
        .isEqualTo(
            ImmutableMap.of(
                "count", live.get(), "mutate", "unmodifiable", "ask", ImmutableMap.of("v", 1)));
  }

  @Test
  public void builder_outputSchema_keepsTheJsonFormOfNullsLargeNumbersFractionsAndMessages() {
    // Arrange
    Map<String, @Nullable Object> values = new HashMap<>();
    values.put("note", null);
    values.put("huge", new BigInteger("123456789012345678901234567890"));
    values.put("wide", 1L << 40);
    values.put("half", 2.5);
    FunctionNode<Content, Map<String, Object>> numbers =
        FunctionNodes.builder(Content.class, new TypeReference<Map<String, Object>>() {})
            .name("numbers")
            .outputSchema(
                object(
                    ImmutableMap.of(
                        "note",
                        nullable(STRING),
                        "huge",
                        INTEGER,
                        "wide",
                        INTEGER,
                        "half",
                        typed(Type.Known.NUMBER))))
            .body((ctx, message) -> values)
            .build();
    FunctionNode<Content, Content> message =
        reply().toBuilder().outputSchema(reply().outputSchema().orElseThrow()).build();

    // Act
    RunResult numbersRun = run(chain(numbers));
    RunResult messageRun = run(chain(message));
    RunResult uncheckedMessageRun = run(chain(reply()));

    // Assert
    assertThat(numbersRun.outputAt("wf@1/numbers@1")).isEqualTo(values);
    assertThat(numbersRun.outputAt("wf@1/numbers@1"))
        .isEqualTo(numbersRun.storedOutputAt("wf@1/numbers@1"));
    assertThat(messageRun.outputAt("wf@1/reply@1"))
        .isEqualTo(uncheckedMessageRun.outputAt("wf@1/reply@1"));
    assertThat(messageRun.outputAt("wf@1/reply@1"))
        .isEqualTo(messageRun.storedOutputAt("wf@1/reply@1"));
  }

  @Test
  public void runNode_functionNodeChildWithAnInputOutsideItsBuilderSchema_failsTheCaller() {
    // Arrange
    AtomicInteger childRuns = new AtomicInteger();
    FunctionNode<Order, String> child =
        countingOrderNode(childRuns).toBuilder()
            .inputSchema(object(ImmutableMap.of("quantity", INTEGER)))
            .build();

    // Act
    RunResult result = run(chain(handing(ImmutableMap.of("id", "a1", "quantity", "three"), child)));

    // Assert
    assertThat(result.errorMessage("NodeInputValidationException"))
        .isEqualTo(
            "validation error: input of node 'child' does not match its schema: 'quantity' is not"
                + " an integer");
    assertThat(result.eventsAt("wf@1/parent@1").stream().map(Event::errorCode))
        .contains(Optional.of(new FinishReason("NodeInputValidationException")));
    assertThat(result.eventsAt("wf@1/parent@1/child@1")).isEmpty();
    assertThat(childRuns.get()).isEqualTo(0);
  }

  @Test
  public void runNode_functionNodeChildWithAnInputItsPortCannotRead_failsTheCallerBeforeItStarts() {
    // Arrange
    AtomicInteger childRuns = new AtomicInteger();
    FunctionNode<Order, String> child = countingOrderNode(childRuns);

    // Act
    RunResult result = run(chain(handing("three", child)));

    // Assert: the caller fails with the port's error itself, and the child sends nothing.
    assertThat(result.errorMessage("NodeInputValidationException"))
        .isEqualTo(
            "validation error: input of node 'child' does not match "
                + Order.class.getName()
                + ".");
    assertThat(result.eventsAt("wf@1/parent@1").stream().map(Event::errorCode))
        .contains(Optional.of(new FinishReason("NodeInputValidationException")));
    assertThat(result.eventsAt("wf@1/parent@1/child@1")).isEmpty();
    assertThat(childRuns.get()).isEqualTo(0);
  }

  @Test
  public void runNode_callerCatchingAnInputItsFunctionNodeChildCannotRead_continues() {
    // Arrange
    AtomicInteger childRuns = new AtomicInteger();
    FunctionNode<Order, String> child = countingOrderNode(childRuns);
    FunctionNode<Content, String> parent =
        FunctionNodes.builder(Content.class, String.class)
            .name("parent")
            .rerunOnResume(true)
            .body((ctx, message) -> {
              try {
                return String.valueOf(ctx.runNode(child, "three").blockingGet());
              } catch (NodeInputValidationException e) {
                return "fallback";
              }
            })
            .build();

    // Act
    RunResult result = run(chain(parent));

    // Assert
    result.assertCompleted();
    assertThat(result.outputAt("wf@1/parent@1")).isEqualTo("fallback");
    assertThat(result.eventsAt("wf@1/parent@1/child@1")).isEmpty();
    assertThat(childRuns.get()).isEqualTo(0);
  }

  @Test
  public void build_edgeIntoANodeThatIsNotAFunctionNode_checksItsOpenSchema() {
    // Arrange: such a node infers nothing, so its schema takes keys it does not list.
    FunctionNode<Content, String> text =
        FunctionNodes.of("text", Content.class, String.class, (ctx, message) -> message.text());
    JoinNode wantsInteger = JoinNode.builder().name("join").inputSchema(INTEGER).build();
    JoinNode wantsId =
        JoinNode.builder()
            .name("join")
            .inputSchema(object(ImmutableMap.of("id", STRING), "id"))
            .build();

    // Act
    WorkflowConfigurationException error =
        assertThrows(WorkflowConfigurationException.class, () -> chain(text, wantsInteger));
    Workflow workflow = chain(fullOrder(), wantsId);

    // Assert
    assertThat(error).hasMessageThat().startsWith("Schema mismatch on edge text -> join.");
    assertThat(workflow.graph()).isPresent();
  }

  @Test
  public void build_recordsIntoPortsThatReadOtherKeysThanTheyWrite_buildAndRun() {
    // Arrange: Invoice writes a total it does not read; Login reads a password it does not write.
    FunctionNode<Content, Order> order =
        FunctionNodes.of("order", Content.class, Order.class, (ctx, m) -> new Order("a1", 2));
    FunctionNode<Invoice, String> invoice =
        FunctionNodes.of(
            "invoice", Invoice.class, String.class, (ctx, i) -> i.id() + "=" + i.getTotal());
    FunctionNode<Content, Creds> creds =
        FunctionNodes.of("creds", Content.class, Creds.class, (ctx, m) -> new Creds("ann", "pw"));
    FunctionNode<Login, String> login =
        FunctionNodes.of(
            "login", Login.class, String.class, (ctx, l) -> l.user() + ":" + l.password().length());

    // Act
    RunResult invoiced = run(chain(order, invoice));
    RunResult loggedIn = run(chain(creds, login));

    // Assert
    invoiced.assertCompleted();
    loggedIn.assertCompleted();
    assertThat(invoiced.outputAt("wf@1/invoice@1")).isEqualTo("a1=20");
    assertThat(loggedIn.outputAt("wf@1/login@1")).isEqualTo("ann:2");
  }

  @Test
  public void build_sameTypeThatWritesKeysItNeverReads_buildsAndRuns() {
    // Arrange: Invoice writes a total it derives, Login a read-only role, and InvoiceLine a nested
    // total.
    FunctionNode<Content, Invoice> invoice =
        FunctionNodes.of("invoice", Content.class, Invoice.class, (ctx, m) -> new Invoice("a1", 2));
    FunctionNode<Invoice, String> bill =
        FunctionNodes.of(
            "bill", Invoice.class, String.class, (ctx, i) -> i.id() + "=" + i.getTotal());
    FunctionNode<Content, Login> signIn =
        FunctionNodes.of(
            "sign_in", Content.class, Login.class, (ctx, m) -> new Login("ann", "pw", "admin"));
    FunctionNode<Login, String> check =
        FunctionNodes.of("check", Login.class, String.class, (ctx, l) -> l.user() + ":" + l.role());
    FunctionNode<Content, InvoiceLine> line =
        FunctionNodes.of(
            "line",
            Content.class,
            InvoiceLine.class,
            (ctx, m) -> new InvoiceLine("l1", new Invoice("a1", 2)));
    FunctionNode<InvoiceLine, String> label =
        FunctionNodes.of("label", InvoiceLine.class, String.class, (ctx, l) -> l.label());

    // Act
    RunResult billed = run(chain(invoice, bill));
    RunResult signedIn = run(chain(signIn, check));
    RunResult labeled = run(chain(line, label));

    // Assert: all run, and the successor reads no written-only key.
    billed.assertCompleted();
    signedIn.assertCompleted();
    labeled.assertCompleted();
    assertThat(billed.outputAt("wf@1/bill@1")).isEqualTo("a1=20");
    assertThat(signedIn.outputAt("wf@1/check@1")).isEqualTo("ann:null");
    assertThat(labeled.outputAt("wf@1/label@1")).isEqualTo("l1");
  }

  @Test
  public void build_keyTheTargetOnlyWritesWithAnotherType_fails() {
    // Arrange: Invoice writes total as an integer it never reads, and Quote writes it as a string.
    FunctionNode<Content, Quote> quote =
        FunctionNodes.of("quote", Content.class, Quote.class, (ctx, m) -> new Quote("a1", 2, "x"));
    FunctionNode<Invoice, String> invoice =
        FunctionNodes.of("invoice", Invoice.class, String.class, (ctx, i) -> i.id());

    // Act
    WorkflowConfigurationException error =
        assertThrows(WorkflowConfigurationException.class, () -> chain(quote, invoice));

    // Assert: the type of total is the cause, so the message suggests no way to accept a key.
    assertThat(error).hasMessageThat().startsWith("Schema mismatch on edge quote -> invoice.");
    assertThat(error).hasMessageThat().doesNotContain("does not read");
  }

  @Test
  public void build_sameTypeThatWritesAKeyUnderAnotherNameThanItReads_buildsAndReadsNull() {
    // Arrange: Slip writes label but its setter reads lable.
    FunctionNode<Content, Slip> slip =
        FunctionNodes.of(
            "slip",
            Content.class,
            Slip.class,
            (ctx, m) -> {
              Slip written = new Slip();
              written.setLable("x");
              return written;
            });
    FunctionNode<Slip, String> title =
        FunctionNodes.of(
            "title", Slip.class, String.class, (ctx, s) -> String.valueOf(s.getLabel()));

    // Act
    RunResult result = run(chain(slip, title));

    // Assert: the build cannot tell this from a derived key, so the successor reads null.
    result.assertCompleted();
    assertThat(result.outputAt("wf@1/title@1")).isEqualTo("null");
  }

  @Test
  public void build_sameTypeThatReadsNothing_buildsAndReadsItsDefault() {
    // Arrange: Tally reads none of the keys it writes, alone or nested in TallyLine.
    FunctionNode<Content, Tally> tally =
        FunctionNodes.of(
            "tally",
            Content.class,
            Tally.class,
            (ctx, m) -> {
              Tally written = new Tally();
              written.n = 7;
              return written;
            });
    FunctionNode<Tally, Integer> count =
        FunctionNodes.of("count", Tally.class, Integer.class, (ctx, t) -> t.getCount());
    FunctionNode<Content, TallyLine> line =
        FunctionNodes.of(
            "line", Content.class, TallyLine.class, (ctx, m) -> new TallyLine("t1", new Tally()));
    FunctionNode<TallyLine, String> id =
        FunctionNodes.of("id", TallyLine.class, String.class, (ctx, t) -> t.id());

    // Act
    RunResult counted = run(chain(tally, count));
    RunResult identified = run(chain(line, id));

    // Assert: as in ADK Python, the successor gets a default Tally, not the written count.
    counted.assertCompleted();
    identified.assertCompleted();
    assertThat(counted.outputAt("wf@1/count@1")).isEqualTo(3);
    assertThat(identified.outputAt("wf@1/id@1")).isEqualTo("t1");
  }

  @Test
  public void build_typeIntoATypeThatReadsNothing_failsNamingTheKeyAndTheFixes() {
    // Arrange: Tally takes only the count it writes, so a key no Tally writes still fails.
    FunctionNode<Content, Order> order =
        FunctionNodes.of("order", Content.class, Order.class, (ctx, m) -> new Order("a1", 2));
    FunctionNode<Tally, Integer> count =
        FunctionNodes.of("count", Tally.class, Integer.class, (ctx, t) -> t.getCount());

    // Act
    WorkflowConfigurationException error =
        assertThrows(WorkflowConfigurationException.class, () -> chain(order, count));

    // Assert
    assertThat(error).hasMessageThat().contains("does not read these keys: id, quantity.");
  }

  @Test
  public void build_builderSchemaIntoAClosedRecord_namesTheKeysOfEachBranchListedOrRequired() {
    // Arrange: the union requires pager, one branch requires fax and lists no properties, and
    // the other lists phone.
    Schema output =
        Schema.builder()
            .anyOf(
                ImmutableList.of(
                    Schema.builder()
                        .type(Type.Known.OBJECT)
                        .required(ImmutableList.of("fax"))
                        .build(),
                    object(ImmutableMap.of("phone", STRING))))
            .required(ImmutableList.of("pager"))
            .build();
    FunctionNode<Content, Object> contact =
        FunctionNodes.builder(Content.class, Object.class)
            .name("contact")
            .outputSchema(output)
            .body((ctx, m) -> ImmutableMap.of())
            .build();
    FunctionNode<Customer, String> customer =
        FunctionNodes.of(
            "customer", Customer.class, String.class, (ctx, c) -> String.valueOf(c.email()));

    // Act
    WorkflowConfigurationException error =
        assertThrows(WorkflowConfigurationException.class, () -> chain(contact, customer));

    // Assert
    assertThat(error)
        .hasMessageThat()
        .contains("does not read these keys: fax, phone, pager. To accept them");
  }

  @Test
  public void build_contentIntoASchemaWithAnOptionalRole_buildsAndRuns() {
    // Arrange: a Content omits an unset role rather than writing null.
    FunctionNode<Content, Content> model =
        FunctionNodes.of(
            "model",
            Content.class,
            Content.class,
            (ctx, m) -> Content.builder().role("model").parts(Part.fromText("hi")).build());
    FunctionNode<Map<String, Object>, Object> role =
        FunctionNodes.builder(new TypeReference<Map<String, Object>>() {}, Object.class)
            .name("role")
            .inputSchema(object(ImmutableMap.of("role", STRING)))
            .body((ctx, message) -> message.get("role"))
            .build();

    // Act
    RunResult result = run(chain(model, role));

    // Assert
    result.assertCompleted();
    assertThat(result.outputAt("wf@1/role@1")).isEqualTo("model");
  }

  @Test
  public void build_recordWithAnEventKeyIntoAnEventPort_buildsAndRuns() {
    // Arrange: an Event port reads each key as optional, as Event.fromJson does.
    FunctionNode<Content, Authored> authored =
        FunctionNodes.of(
            "authored", Content.class, Authored.class, (ctx, m) -> new Authored("ann"));
    FunctionNode<Event, String> author =
        FunctionNodes.of("author", Event.class, String.class, (ctx, event) -> event.author());

    // Act
    RunResult result = run(chain(authored, author));

    // Assert
    result.assertCompleted();
    assertThat(result.outputAt("wf@1/author@1")).isEqualTo("ann");
  }

  @Test
  public void schemas_keysOnlyReadOrOnlyWritten_areLeftOutOfOutputOrOptionalOnInput() {
    // Act
    Optional<Schema> notepadIn = inputSchema(Notepad.class);
    Optional<Schema> notepadOut = outputSchema(Notepad.class);
    Optional<Schema> invoiceIn = inputSchema(Invoice.class);
    Optional<Schema> invoiceOut = outputSchema(Invoice.class);
    Optional<Schema> loginIn = inputSchema(Login.class);
    Optional<Schema> loginOut = outputSchema(Login.class);

    // Assert: Jackson leaves a field or setter property it does not read at its default.
    assertThat(notepadIn).hasValue(object(ImmutableMap.of("id", STRING, "note", STRING)));
    assertThat(notepadOut).hasValue(object(ImmutableMap.of("id", STRING), "id"));
    assertThat(invoiceIn)
        .hasValue(
            object(
                ImmutableMap.of("id", STRING, "quantity", INTEGER, "total", INTEGER),
                "id",
                "quantity"));
    assertThat(invoiceOut.orElseThrow().required())
        .hasValue(ImmutableList.of("id", "quantity", "total"));
    assertThat(loginIn)
        .hasValue(
            object(ImmutableMap.of("user", STRING, "password", STRING, "role", STRING), "user"));
    assertThat(loginOut)
        .hasValue(object(ImmutableMap.of("user", STRING, "role", STRING), "user", "role"));
  }

  @Test
  public void build_sameTypeUnderClassInclusionOrFlatKeysIntoUnwrapped_builds() {
    // Arrange: NON_NULL omits only nullable keys, and an unwrapped port infers no schema.
    FunctionNode<Content, Counted> counts =
        FunctionNodes.of(
            "counts",
            Content.class,
            Counted.class,
            (ctx, m) -> new Counted(1, "a", null, Optional.empty()));
    FunctionNode<Counted, Integer> count =
        FunctionNodes.of("count", Counted.class, Integer.class, (ctx, c) -> c.count());
    FunctionNode<Content, FlatOut> flatOut =
        FunctionNodes.of(
            "flat_out", Content.class, FlatOut.class, (ctx, m) -> new FlatOut("l", "a1", 2));
    FunctionNode<Flat, String> flat =
        FunctionNodes.of("flat", Flat.class, String.class, (ctx, f) -> f.label());
    FunctionNode<SetterFlat, String> setterFlat =
        FunctionNodes.of("setter_flat", SetterFlat.class, String.class, (ctx, f) -> f.label);

    // Act
    Workflow counted = chain(counts, count);
    Workflow flattened = chain(flatOut, flat);
    Workflow setterFlattened = chain(flatOut, setterFlat);

    // Assert
    assertThat(counted.graph()).isPresent();
    assertThat(flattened.graph()).isPresent();
    assertThat(setterFlattened.graph()).isPresent();
  }

  @Test
  public void build_sameTypeUnderClassNonDefaultOrNonEmpty_builds() {
    // Arrange: such a key may be omitted on write, and an absent one reads as its default.
    FunctionNode<Content, Count> makeCount =
        FunctionNodes.of("make_count", Content.class, Count.class, (ctx, m) -> new Count(0));
    FunctionNode<Count, Integer> readCount =
        FunctionNodes.of("read_count", Count.class, Integer.class, (ctx, c) -> c.count());
    FunctionNode<Content, Tags> makeTags =
        FunctionNodes.of(
            "make_tags", Content.class, Tags.class, (ctx, m) -> new Tags("", ImmutableList.of()));
    FunctionNode<Tags, String> readTags =
        FunctionNodes.of("read_tags", Tags.class, String.class, (ctx, t) -> t.text());

    // Act
    Workflow counts = chain(makeCount, readCount);
    Workflow tags = chain(makeTags, readTags);

    // Assert
    assertThat(counts.graph()).isPresent();
    assertThat(tags.graph()).isPresent();
  }

  @Test
  public void build_producerThatMayOmitAKeyTheTargetNeeds_fails() {
    // Arrange: Defaults omits a value equal to its initializer, and Labeled an empty label.
    FunctionNode<Content, Defaults> defaults =
        FunctionNodes.of("defaults", Content.class, Defaults.class, (ctx, m) -> new Defaults());
    FunctionNode<View, Status> view =
        FunctionNodes.of("view", View.class, Status.class, (ctx, v) -> v.status());
    FunctionNode<Content, Labeled> makeLabeled =
        FunctionNodes.of(
            "make_labeled", Content.class, Labeled.class, (ctx, m) -> new Labeled("", 1));
    FunctionNode<Labeled, String> readLabeled =
        FunctionNodes.of("read_labeled", Labeled.class, String.class, (ctx, l) -> l.label());

    // Act
    WorkflowConfigurationException intoView =
        assertThrows(WorkflowConfigurationException.class, () -> chain(defaults, view));
    WorkflowConfigurationException intoLabeled =
        assertThrows(WorkflowConfigurationException.class, () -> chain(makeLabeled, readLabeled));

    // Assert
    assertThat(intoView).hasMessageThat().startsWith("Schema mismatch on edge defaults -> view.");
    assertThat(intoLabeled)
        .hasMessageThat()
        .startsWith("Schema mismatch on edge make_labeled -> read_labeled.");
  }

  @Test
  public void outputSchema_unwrappedGetterBesideOverloadedSetters_inferNone() {
    // Act
    Optional<Schema> schema = outputSchema(OverFlat.class);

    // Assert: Jackson cannot pick a setter, but the getter still writes the order's keys.
    assertThat(schema).isEmpty();
  }

  @Test
  public void outputSchema_nonDefaultNestedRecordOrPropertyLevelAlways_staysRequired() {
    // Act
    Optional<Schema> packed = outputSchema(Packed.class);
    Optional<Schema> overridden = outputSchema(Overridden.class);

    // Assert: NON_DEFAULT always writes a non-null record.
    assertThat(packed).hasValue(object(ImmutableMap.of("count", INTEGER, "order", ORDER), "order"));
    assertThat(overridden)
        .hasValue(object(ImmutableMap.of("text", STRING, "note", STRING), "text"));
  }

  @Test
  public void build_recordIntoAnAliasOfItsKey_buildsAndRuns() {
    // Arrange: Aliased reads its quantity from a qty key too.
    FunctionNode<Content, Qty> qty =
        FunctionNodes.of("qty", Content.class, Qty.class, (ctx, m) -> new Qty(3));
    FunctionNode<Aliased, String> aliased =
        FunctionNodes.of("aliased", Aliased.class, String.class, (ctx, a) -> "x" + a.quantity());

    // Act
    RunResult result = run(chain(qty, aliased));

    // Assert
    result.assertCompleted();
    assertThat(result.outputAt("wf@1/aliased@1")).isEqualTo("x3");
  }

  @Test
  public void builder_withoutABody_failsAtBuild() {
    FunctionNode.Builder<String, String> builder =
        FunctionNodes.builder(String.class, String.class).name("empty");

    IllegalStateException error = assertThrows(IllegalStateException.class, builder::build);

    assertThat(error).hasMessageThat().contains("requires body");
  }

  @Test
  public void of_listOfRecordsPort_readsEachElementAsARecord() {
    // Arrange: a list of maps feeds a list-of-records port.
    AtomicReference<List<Section>> received = new AtomicReference<>();
    FunctionNode<Content, Object> upstream =
        FunctionNodes.of(
            "upstream",
            Content.class,
            Object.class,
            (ctx, message) ->
                ImmutableList.of(
                    ImmutableMap.of("section_name", "s1", "content", "c1"),
                    ImmutableMap.of("section_name", "s2", "content", "c2")));
    FunctionNode<List<Section>, String> aggregate =
        FunctionNodes.of(
            "aggregate",
            new TypeReference<List<Section>>() {},
            String.class,
            (ctx, sections) -> {
              received.set(sections);
              return "Done";
            });

    RunResult result = run(chain(upstream, aggregate));

    result.assertCompleted();
    assertThat(received.get())
        .containsExactly(new Section("s1", "c1"), new Section("s2", "c2"))
        .inOrder();
  }

  @Test
  public void of_mapOfRecordsPort_readsEachValueAsARecord() {
    // Arrange: a map of maps feeds a map-of-records port.
    AtomicReference<Map<String, Section>> received = new AtomicReference<>();
    FunctionNode<Content, Object> upstream =
        FunctionNodes.of(
            "upstream",
            Content.class,
            Object.class,
            (ctx, message) ->
                ImmutableMap.of(
                    "one", ImmutableMap.of("section_name", "s1", "content", "c1"),
                    "two", ImmutableMap.of("section_name", "s2", "content", "c2")));
    FunctionNode<Map<String, Section>, String> aggregate =
        FunctionNodes.builder(new TypeReference<Map<String, Section>>() {}, String.class)
            .name("aggregate")
            .body(
                (ctx, sections) -> {
                  received.set(sections);
                  return "Done";
                })
            .build();

    RunResult result = run(chain(upstream, aggregate));

    result.assertCompleted();
    assertThat(received.get())
        .containsExactly("one", new Section("s1", "c1"), "two", new Section("s2", "c2"));
  }

  @Test
  public void of_numberIntoAListPort_failsTheNode() {
    // Arrange: a number feeds a list port, by an Object output the build does not check.
    FunctionNode<Content, Object> number =
        FunctionNodes.of("number", Content.class, Object.class, (ctx, message) -> 123);
    FunctionNode<List<Section>, String> first =
        FunctionNodes.of(
            "first",
            new TypeReference<List<Section>>() {},
            String.class,
            (ctx, sections) -> sections.get(0).sectionName());

    RunResult result = run(chain(number, first));

    assertThat(result.errorMessage("NodeInputValidationException"))
        .isEqualTo(
            "validation error: input of node 'first' does not match java.util.List<"
                + Section.class.getName()
                + ">.");
  }

  @Test
  public void of_polymorphicPort_failsAtBuild() {
    WorkflowConfigurationException error =
        assertThrows(
            WorkflowConfigurationException.class,
            () -> FunctionNodes.of("n", Shape.class, String.class, (ctx, in) -> ""));

    assertThat(error).hasMessageThat().contains("is polymorphic (@JsonTypeInfo)");
  }

  @Test
  public void of_numberPort_failsAtBuildSuggestingAConcreteNumber() {
    WorkflowConfigurationException error =
        assertThrows(
            WorkflowConfigurationException.class,
            () -> FunctionNodes.of("n", Number.class, String.class, (ctx, in) -> ""));

    assertThat(error).hasMessageThat().contains("Declare the port as Long, Double or BigDecimal");
  }

  @Test
  public void of_charSequencePort_failsAtBuildSuggestingString() {
    WorkflowConfigurationException error =
        assertThrows(
            WorkflowConfigurationException.class,
            () -> FunctionNodes.of("n", CharSequence.class, String.class, (ctx, in) -> ""));

    assertThat(error).hasMessageThat().contains("Declare the port as String");
  }

  @Test
  public void of_outputTypeWithoutProperties_failsAtBuild() {
    WorkflowConfigurationException error =
        assertThrows(
            WorkflowConfigurationException.class,
            () -> FunctionNodes.of("n", Content.class, NoProperties.class, (ctx, in) -> null));

    assertThat(error).hasMessageThat().contains("cannot write as JSON");
  }

  @Test
  public void of_genaiOutputTypeWithoutProperties_failsAtBuild() {
    // Act: a port writes a genai type with genai's own mapper, which cannot write this one.
    WorkflowConfigurationException error =
        assertThrows(
            WorkflowConfigurationException.class,
            () -> FunctionNodes.of("n", Content.class, GenaiNoProperties.class, (ctx, in) -> null));

    // Assert
    assertThat(error).hasMessageThat().contains("cannot write as JSON");
  }

  @Test
  public void of_inputTypeCreatableOnlyFromAString_failsAtBuild() {
    WorkflowConfigurationException error =
        assertThrows(
            WorkflowConfigurationException.class,
            () -> FunctionNodes.of("n", StringOnly.class, String.class, (ctx, in) -> ""));

    assertThat(error).hasMessageThat().contains("only from a string or number");
  }

  @Test
  public void of_genaiInputTypeCreatableOnlyFromAString_failsAtBuild() {
    // Act: genai's own mapper, which reads a genai port, creates this one only from a string.
    WorkflowConfigurationException error =
        assertThrows(
            WorkflowConfigurationException.class,
            () -> FunctionNodes.of("n", GenaiStringOnly.class, String.class, (ctx, in) -> ""));

    // Assert
    assertThat(error).hasMessageThat().contains("only from a string or number");
  }

  @Test
  public void builder_mapPortWithAnUnreadableKey_failsAtBuild() {
    TypeReference<Map<Order, String>> port = new TypeReference<>() {};

    WorkflowConfigurationException error =
        assertThrows(
            WorkflowConfigurationException.class, () -> FunctionNodes.builder(port, String.class));

    assertThat(error).hasMessageThat().contains("cannot read as a map key");
  }

  @Test
  public void of_abstractTypesWithACreator_roundTrip() {
    FunctionNode<Content, Range> pick =
        FunctionNodes.of("pick", Content.class, Range.class, (ctx, m) -> new SimpleRange(2, 5));
    FunctionNode<Range, Point> place =
        FunctionNodes.of(
            "place", Range.class, Point.class, (ctx, r) -> Point.create(r.high() - r.low()));
    FunctionNode<Point, Integer> readX =
        FunctionNodes.of("read_x", Point.class, Integer.class, (ctx, point) -> point.x());

    RunResult result = run(chain(pick, place, readX));

    result.assertCompleted();
    assertThat(result.outputAt("wf@1/pick@1")).isEqualTo(ImmutableMap.of("low", 2, "high", 5));
    assertThat(result.outputAt("wf@1/read_x@1")).isEqualTo(3);
  }

  @Test
  public void of_valueTypeWrittenAsAString_roundTrips() {
    FunctionNode<Content, OrderId> makeId =
        FunctionNodes.of("make_id", Content.class, OrderId.class, (ctx, m) -> new OrderId("A-1"));
    FunctionNode<OrderId, String> readId =
        FunctionNodes.of("read_id", OrderId.class, String.class, (ctx, id) -> "id " + id.value());

    RunResult result = run(chain(makeId, readId));

    result.assertCompleted();
    assertThat(result.outputAt("wf@1/make_id@1")).isEqualTo("A-1");
    assertThat(result.outputAt("wf@1/read_id@1")).isEqualTo("id A-1");
  }

  @Test
  public void of_genericOutputPort_writesEachElementInJsonForm() {
    FunctionNode<Content, List<Section>> sections =
        FunctionNodes.of(
            "sections",
            Content.class,
            new TypeReference<List<Section>>() {},
            (ctx, m) -> ImmutableList.of(new Section("s1", "c1")));

    RunResult result = run(chain(sections));

    result.assertCompleted();
    assertThat(result.outputAt("wf@1/sections@1"))
        .isEqualTo(ImmutableList.of(ImmutableMap.of("section_name", "s1", "content", "c1")));
  }

  @Test
  public void of_inputTypeJacksonCannotCreate_failsAtBuild() {
    WorkflowConfigurationException error =
        assertThrows(
            WorkflowConfigurationException.class,
            () -> FunctionNodes.of("n", NoCreator.class, String.class, (ctx, in) -> in.label));

    assertThat(error).hasMessageThat().contains("cannot create from JSON");
  }

  @Test
  public void of_inputTypeJacksonCannotWrite_failsAtBuild() {
    WorkflowConfigurationException error =
        assertThrows(
            WorkflowConfigurationException.class,
            () -> FunctionNodes.of("n", Token.class, String.class, (ctx, in) -> ""));

    assertThat(error).hasMessageThat().contains("The input of node 'n'");
    assertThat(error).hasMessageThat().contains("cannot write as JSON");
  }

  @Test
  public void of_listOfAnUncreatableType_failsAtBuildNamingTheElement() {
    TypeReference<List<NoCreator>> port = new TypeReference<>() {};

    WorkflowConfigurationException error =
        assertThrows(
            WorkflowConfigurationException.class,
            () -> FunctionNodes.of("n", port, String.class, (ctx, in) -> ""));

    assertThat(error).hasMessageThat().startsWith("An element of the input of node 'n'");
  }

  @Test
  public void of_optionalPort_failsAtBuild() {
    TypeReference<Optional<String>> port = new TypeReference<>() {};

    WorkflowConfigurationException error =
        assertThrows(
            WorkflowConfigurationException.class,
            () -> FunctionNodes.of("n", port, String.class, (ctx, in) -> ""));

    assertThat(error).hasMessageThat().contains("Declare it without Optional");
  }

  @Test
  public void of_listOfOptionals_failsAtBuildNamingTheElement() {
    TypeReference<List<Optional<Order>>> port = new TypeReference<>() {};

    WorkflowConfigurationException error =
        assertThrows(
            WorkflowConfigurationException.class,
            () -> FunctionNodes.of("n", port, String.class, (ctx, in) -> ""));

    assertThat(error).hasMessageThat().startsWith("An element of the input of node 'n'");
    assertThat(error).hasMessageThat().contains("Declare it without Optional");
  }

  @Test
  public void of_optionalOutputPort_failsAtBuild() {
    TypeReference<Optional<Order>> port = new TypeReference<>() {};

    WorkflowConfigurationException error =
        assertThrows(
            WorkflowConfigurationException.class,
            () -> FunctionNodes.of("n", Content.class, port, (ctx, in) -> Optional.empty()));

    assertThat(error).hasMessageThat().startsWith("The output of node 'n'");
    assertThat(error).hasMessageThat().contains("Declare it without Optional");
  }

  @Test
  public void of_listOfOptionalsOutputPort_failsAtBuildNamingTheElement() {
    TypeReference<List<Optional<Order>>> port = new TypeReference<>() {};

    WorkflowConfigurationException error =
        assertThrows(
            WorkflowConfigurationException.class,
            () -> FunctionNodes.of("n", Content.class, port, (ctx, in) -> ImmutableList.of()));

    assertThat(error).hasMessageThat().startsWith("An element of the output of node 'n'");
    assertThat(error).hasMessageThat().contains("Declare it without Optional");
  }

  @Test
  public void builder_portTypeWithATypeVariable_failsAtBuild() {
    // Arrange: a TypeReference made in a generic method cannot capture its type argument.
    TypeReference<List<Order>> port = listPort();

    WorkflowConfigurationException error =
        assertThrows(
            WorkflowConfigurationException.class, () -> FunctionNodes.builder(port, String.class));

    assertThat(error).hasMessageThat().contains("holds T, which a TypeReference cannot capture");
  }

  @Test
  public void builder_portTypeWithAWildcard_failsAtBuild() {
    TypeReference<List<? extends Order>> port = new TypeReference<>() {};

    WorkflowConfigurationException error =
        assertThrows(
            WorkflowConfigurationException.class, () -> FunctionNodes.builder(port, String.class));

    assertThat(error).hasMessageThat().contains("holds the wildcard ? extends");
  }

  private static <T> TypeReference<List<T>> listPort() {
    return new TypeReference<>() {};
  }

  @Test
  public void of_genericRecordPortFedAValueWithMapFields_readsTheFieldTypes() {
    // Arrange: an upstream node hands over a Box whose item is still a map.
    Node upstream =
        emitter("upstream", new Box<Object>(ImmutableMap.of("id", "a1", "quantity", 3)));
    FunctionNode<Box<Order>, String> open =
        FunctionNodes.of(
            "open",
            new TypeReference<Box<Order>>() {},
            String.class,
            (ctx, box) -> box.item().id());

    RunResult result = run(chain(upstream, open));

    result.assertCompleted();
    assertThat(result.outputAt("wf@1/open@1")).isEqualTo("a1");
  }

  @Test
  public void of_genericRecordPortFedAMismatchedField_failsTheNodeInputValidation() {
    Node upstream = emitter("upstream", new Box<String>("bad"));
    FunctionNode<Box<Order>, String> open =
        FunctionNodes.of(
            "open",
            new TypeReference<Box<Order>>() {},
            String.class,
            (ctx, box) -> box.item().id());

    RunResult result = run(chain(upstream, open));

    assertThat(result.errorMessage("NodeInputValidationException"))
        .isEqualTo(
            "validation error: input of node 'open' does not match "
                + Box.class.getName()
                + "<"
                + Order.class.getName()
                + ">.");
  }

  @Test
  @SuppressWarnings("unchecked") // The cast smuggles strings into a list of orders.
  public void of_genericOutputPortGivenElementsOfAnotherType_failsTheNode() {
    FunctionNode<Content, List<Order>> orders =
        FunctionNodes.of(
            "orders",
            Content.class,
            new TypeReference<List<Order>>() {},
            (ctx, m) -> (List<Order>) (List<?>) ImmutableList.of("not an order"));

    RunResult result = run(chain(orders));

    String message = result.errorMessage("IllegalArgumentException");
    assertThat(message).contains("output of node 'orders' does not match");
    assertThat(message).doesNotContain("not an order");
  }

  @Test
  @SuppressWarnings("unchecked") // The cast passes maps as orders.
  public void of_genericOutputPortGivenElementsInJsonForm_writesThemAsThePortType() {
    FunctionNode<Content, List<Order>> orders =
        FunctionNodes.of(
            "orders",
            Content.class,
            new TypeReference<List<Order>>() {},
            (ctx, m) ->
                (List<Order>)
                    (List<?>) ImmutableList.of(ImmutableMap.of("id", "a1", "quantity", 2.0)));

    RunResult result = run(chain(orders));

    result.assertCompleted();
    assertThat(result.outputAt("wf@1/orders@1"))
        .isEqualTo(ImmutableList.of(ImmutableMap.of("id", "a1", "quantity", 2)));
  }

  @Test
  public void of_genericOutputOfATypeJacksonCannotRead_isWritten() {
    // Arrange: an output port need not be readable.
    FunctionNode<Content, Box<NoCreator>> boxed =
        FunctionNodes.of(
            "boxed",
            Content.class,
            new TypeReference<Box<NoCreator>>() {},
            (ctx, m) -> new Box<>(new NoCreator("x", 1)));

    RunResult result = run(chain(boxed));

    result.assertCompleted();
    assertThat(result.outputAt("wf@1/boxed@1"))
        .isEqualTo(ImmutableMap.of("item", ImmutableMap.of("label", "x")));
  }

  @Test
  public void of_typeReadThroughADelegatingMapCreator_roundTrips() {
    FunctionNode<Content, Bag> makeBag =
        FunctionNodes.of(
            "make_bag",
            Content.class,
            Bag.class,
            (ctx, m) -> new Bag(ImmutableMap.of("name", "x")));
    FunctionNode<Bag, String> readBag =
        FunctionNodes.of("read_bag", Bag.class, String.class, (ctx, bag) -> "bag " + bag.getName());

    RunResult result = run(chain(makeBag, readBag));

    result.assertCompleted();
    assertThat(result.outputAt("wf@1/make_bag@1")).isEqualTo(ImmutableMap.of("name", "x"));
    assertThat(result.outputAt("wf@1/read_bag@1")).isEqualTo("bag x");
  }

  @Test
  public void of_interfaceOutputWithoutACreator_failsAtBuild() {
    WorkflowConfigurationException error =
        assertThrows(
            WorkflowConfigurationException.class,
            () -> FunctionNodes.of("n", String.class, Decision.class, (ctx, in) -> null));

    assertThat(error)
        .hasMessageThat()
        .contains("interface or abstract class without a Jackson creator");
  }

  @Test
  public void of_untypedAndAdkPorts_needNoJacksonShape() {
    FunctionNode<Content, Object> echo =
        FunctionNodes.of("echo", Content.class, Object.class, (ctx, message) -> message.text());
    FunctionNode<Object, Void> sink =
        FunctionNodes.of("sink", Object.class, Void.class, (ctx, in) -> null);

    RunResult result = run(chain(echo, sink));

    result.assertCompleted();
    assertThat(result.outputAt("wf@1/echo@1")).isEqualTo("go");
  }

  @Test
  public void emit_stateWrittenAroundEvents_isSentWithTheNextEventAndReadsBackAfterTheStore()
      throws Exception {
    onEveryScheduler(scheduler -> {
      // The store completes on its own threads, as a session service does, not the Runner's.
      SlowStore store = new SlowStore(Schedulers.io(), SLOW_APPEND);
      AtomicReference<String> readBack = new AtomicReference<>();
      FunctionNode<Content, Object> counter =
          emittingNode(
              scheduler,
              "counter",
              (ctx, message) -> {
                ctx.state().put("n", 1);
                ctx.emit(text("first"));
                ctx.state().put("n", 2);
                // "first" is stored by now, so its n=1 can no longer land over n=2.
                readBack.set(ctx.state().get("n") + " " + store.storedTexts);
                ctx.emit(text("second"));
                ctx.state().put("after_second", 3);
                return ctx.state().get("n");
              });

      RunResult result = run(chain(counter), scheduler, store);

      assertThat(readBack.get()).isEqualTo("2 [first]");
      result.assertCompleted();
      assertThat(
              result.eventsAt("wf@1/counter@1").stream()
                  .map(e -> describe(e) + e.actions().stateDelta()))
          .containsExactly("first{n=1}", "second{n=2}", "2{after_second=3}")
          .inOrder();
    });
  }

  @Test
  public void emit_fromTheBodyOrAHelperStillWaitingAtReturn_returnsOnceStored() throws Exception {
    onEveryScheduler(scheduler -> {
      // Arrange: the body returns no output while its helper still waits in emit.
      // The store completes on its own threads, as a session service does, not the Runner's.
      SlowStore store = new SlowStore(Schedulers.io(), SLOW_APPEND);
      AtomicReference<ImmutableList<String>> storedWhenHelperReturned = new AtomicReference<>();
      ExecutorService helper = Executors.newSingleThreadExecutor();
      AtomicReference<Future<?>> helperEmit = new AtomicReference<>();
      FunctionNode<Content, Object> reporter =
          emittingNode(
              scheduler,
              "reporter",
              (ctx, message) -> {
                ctx.emit(text("from the body"));
                helperEmit.set(
                    helper.submit(() -> {
                      ctx.emit(text("from a helper"));
                      storedWhenHelperReturned.set(ImmutableList.copyOf(store.storedTexts));
                    }));
                assertThat(store.appendsStarted.tryAcquire(2, 10, SECONDS)).isTrue();
                return null;
              });

      try {
        run(chain(reporter), scheduler, store).assertCompleted();
        helperEmit.get().get(10, SECONDS);
      } finally {
        helper.shutdownNow();
      }

      assertThat(storedWhenHelperReturned.get())
          .containsExactly("from the body", "from a helper")
          .inOrder();
    });
  }

  @Test
  public void emit_runDisposedWhileWaiting_throwsCancellationOnThisAndEveryLaterCall()
      throws Exception {
    onEveryScheduler(scheduler -> {
      // Arrange: the store never finishes a node event, so emit waits until the cancel.
      // The store completes on its own threads, as a session service does, not the Runner's.
      SlowStore store = new SlowStore(Schedulers.io(), Duration.ofHours(1));
      // The canceled run drops what the body returns, so the body reports through this.
      CompletableFuture<ImmutableList<String>> outcomes = new CompletableFuture<>();
      FunctionNode<Content, Object> stuck =
          emittingNode(
              scheduler,
              "stuck",
              (ctx, message) -> {
                String first = emitOutcome(ctx, "stuck");
                outcomes.complete(ImmutableList.of(first, emitOutcome(ctx, "after the cancel")));
                return "dropped";
              });
      Runner runner = runner(chain(stuck), scheduler, store);
      Session session = runner.sessionService().createSession(APP, USER).blockingGet();
      Disposable run = runner.runAsync(USER, session.id(), text("go")).subscribe();
      assertThat(store.appendsStarted.tryAcquire(10, SECONDS)).isTrue();

      run.dispose();

      assertThat(outcomes.get(10, SECONDS))
          .containsExactly("CancellationException", "CancellationException");
    });
  }

  @Test
  public void emit_runDisposedWhileTheBodyWorks_everyLaterCallThrowsCancellation()
      throws Exception {
    // Arrange: the body works between calls and learns of the cancel only from its interrupt.
    CountDownLatch working = new CountDownLatch(1);
    CompletableFuture<ImmutableList<String>> outcomes = new CompletableFuture<>();
    FunctionNode<Content, Object> importer =
        node(
            "importer",
            (ctx, message) -> {
              working.countDown();
              try {
                Thread.sleep(10_000);
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt(); // The cancel reached the body first.
              }
              String first = emitOutcome(ctx, "batch 1");
              outcomes.complete(ImmutableList.of(first, emitOutcome(ctx, "batch 2")));
              return "dropped";
            });
    Runner runner = runner(chain(importer), null);
    Session session = runner.sessionService().createSession(APP, USER).blockingGet();
    Disposable run = runner.runAsync(USER, session.id(), text("go")).subscribe();
    assertThat(working.await(10, SECONDS)).isTrue();

    run.dispose();

    assertThat(outcomes.get(10, SECONDS))
        .containsExactly("CancellationException", "CancellationException");
  }

  @Test
  public void emit_nodeTimeoutWhileWaiting_throwsCancellationBeforeTheStoreAndFailsTheRun()
      throws Exception {
    // Arrange: the store takes far longer than the node's timeout to store a node event.
    SlowStore store = new SlowStore(Schedulers.io(), Duration.ofSeconds(2));
    // The canceled run drops what the body returns, so the body reports through these.
    CompletableFuture<String> outcome = new CompletableFuture<>();
    CompletableFuture<ImmutableList<String>> storedWhenEmitEnded = new CompletableFuture<>();
    FunctionNode<Content, Object> stuck =
        FunctionNodes.builder(Content.class, Object.class)
            .name("stuck")
            .config(NodeConfig.builder().timeout(Duration.ofMillis(200)).build())
            .body((ctx, message) -> {
              outcome.complete(emitOutcome(ctx, "stuck"));
              storedWhenEmitEnded.complete(ImmutableList.copyOf(store.storedTexts));
              return "dropped";
            })
            .build();

    RunResult result = run(chain(stuck), null, store);

    assertThat(outcome.get(10, SECONDS)).isEqualTo("CancellationException");
    assertThat(storedWhenEmitEnded.get(10, SECONDS)).isEmpty();
    assertThat(result.error()).isInstanceOf(NodeTimeoutException.class);
  }

  @Test
  public void emit_helperWaitingWhenTheRunIsDisposed_throwsCancellation() throws Exception {
    // Arrange: the store never finishes a node event, and the body ignores its interrupt.
    SlowStore store = new SlowStore(Schedulers.io(), Duration.ofHours(1));
    ExecutorService helper = Executors.newSingleThreadExecutor();
    CompletableFuture<String> helperOutcome = new CompletableFuture<>();
    FunctionNode<Content, Object> waiter =
        node("waiter", (ctx, message) -> awaitHelperEmit(ctx, helper, helperOutcome));
    Disposable run = Disposable.empty();
    try {
      Runner runner = runner(chain(waiter), /* scheduler= */ null, store);
      Session session = runner.sessionService().createSession(APP, USER).blockingGet();
      run = runner.runAsync(USER, session.id(), text("go")).subscribe();
      assertThat(store.appendsStarted.tryAcquire(10, SECONDS)).isTrue();

      run.dispose();

      assertThat(helperOutcome.get(10, SECONDS)).isEqualTo("CancellationException");
    } finally {
      run.dispose();
      helper.shutdownNow();
    }
  }

  @Test
  public void emit_nodeTimeoutWhileWaitingThenRetry_retryStartsAfterTheBodyReturnsAndEmits() {
    // Arrange: only the first attempt's event is stored late, after the node's 200 ms timeout.
    SlowStore store =
        new SlowStore(
            Schedulers.io(),
            Duration.ofMillis(600),
            event -> event.content().map(Content::text).orElse("").equals("first"));
    AtomicInteger attempts = new AtomicInteger();
    List<String> timeline = Collections.synchronizedList(new ArrayList<>());
    FunctionNode<Content, Object> reporter =
        FunctionNodes.builder(Content.class, Object.class)
            .name("reporter")
            .config(
                NodeConfig.builder()
                    .timeout(Duration.ofMillis(200))
                    .retryConfig(
                        RetryConfig.builder()
                            .maxAttempts(2)
                            .initialDelay(Duration.ZERO)
                            .jitter(0)
                            .build())
                    .build())
            .body((ctx, message) -> {
              int attempt = attempts.incrementAndGet();
              timeline.add("start " + attempt);
              if (attempt == 1) {
                Content first = text("first");
                assertThrows(CancellationException.class, () -> ctx.emit(first));
                // Outlasts the 600 ms save, so only the wait for the body keeps the retry after it.
                Uninterruptibles.sleepUninterruptibly(1000, MILLISECONDS);
                timeline.add("end 1");
                return "late";
              }
              ctx.emit(text("second"));
              return "retried";
            })
            .build();

    RunResult result = run(chain(reporter), /* scheduler= */ null, store);

    result.assertCompleted();
    assertThat(timeline).containsExactly("start 1", "end 1", "start 2").inOrder();
    assertThat(result.outputAt("wf@1/reporter@1")).isEqualTo("retried");
    assertThat(result.eventsAt("wf@1/reporter@1").stream().map(FunctionNodeTest::describe))
        .contains("second");
  }

  @Test
  public void runNode_ofAnotherNodeUnderTheBodysContext_failsWithIllegalState() {
    // Arrange: "outer" runs "inner" itself, under its own context, instead of through ctx.runNode.
    AtomicInteger innerRuns = new AtomicInteger();
    FunctionNode<Object, String> inner =
        FunctionNodes.of(
            "inner",
            Object.class,
            String.class,
            (ctx, in) -> {
              innerRuns.incrementAndGet();
              return "inner out";
            });
    AtomicReference<IllegalStateException> error = new AtomicReference<>();
    FunctionNode<Content, Object> outer =
        node(
            "outer",
            (ctx, message) -> {
              error.set(
                  assertThrows(
                      IllegalStateException.class,
                      () -> inner.runNode(ctx, null).ignoreElements().blockingAwait()));
              return "done";
            });

    run(chain(outer)).assertCompleted();

    assertThat(error.get()).hasMessageThat().contains("call ctx.runNode");
    assertThat(innerRuns.get()).isEqualTo(0);
  }

  @Test
  public void runNode_ofItselfUnderItsBodysContext_failsWithIllegalState() {
    AtomicReference<FunctionNode<Content, Object>> self = new AtomicReference<>();
    AtomicInteger runs = new AtomicInteger();
    AtomicReference<IllegalStateException> error = new AtomicReference<>();
    FunctionNode<Content, Object> recursive =
        node(
            "recursive",
            (ctx, message) -> {
              if (runs.incrementAndGet() > 1) {
                return "nested"; // Reached only if the nested run starts.
              }
              error.set(
                  assertThrows(
                      IllegalStateException.class,
                      () -> self.get().runNode(ctx, message).ignoreElements().blockingAwait()));
              return "done";
            });
    self.set(recursive);

    run(chain(recursive)).assertCompleted();

    assertThat(error.get()).hasMessageThat().contains("call ctx.runNode");
    assertThat(runs.get()).isEqualTo(1);
  }

  @Test
  public void runNode_fromACustomNode_failsWithIllegalState() {
    AtomicInteger innerRuns = new AtomicInteger();
    FunctionNode<Content, Object> inner =
        node(
            "inner",
            (ctx, message) -> {
              innerRuns.incrementAndGet();
              return "done";
            });

    RunResult result = run(chain(new TestNode("custom", inner::runNode)));

    assertThat(result.errorMessage("IllegalStateException")).contains("call ctx.runNode");
    assertThat(innerRuns.get()).isEqualTo(0);
  }

  @Test
  public void emit_partialEvent_isNotStoredAndReleasesNoLaterEventWithItsId() throws Exception {
    // Arrange: a helper's event keeps the run busy, so the partial event waits in line.
    SlowStore store = new SlowStore(Schedulers.io(), SLOW_APPEND);
    ExecutorService helper = Executors.newSingleThreadExecutor();
    AtomicReference<ImmutableList<String>> storedWhenEmitReturned = new AtomicReference<>();
    FunctionNode<Content, Object> typist =
        node(
            "typist",
            (ctx, message) -> {
              Future<?> first = helper.submit(() -> ctx.emit(text("first")));
              assertThat(store.appendsStarted.tryAcquire(10, SECONDS)).isTrue();
              ctx.state().put("k", 1);
              ctx.emit(Event.builder().id("x").partial(true).content(text("typing")).build());
              ctx.emit(Event.builder().id("x").content(text("typed")).build());
              storedWhenEmitReturned.set(ImmutableList.copyOf(store.storedTexts));
              first.get(10, SECONDS);
              return "done";
            });

    RunResult result;
    try {
      result = run(chain(typist), Schedulers.io(), store);
    } finally {
      helper.shutdownNow();
    }

    result.assertCompleted();
    ImmutableList<Event> events = result.eventsAt("wf@1/typist@1");
    assertThat(events.stream().map(e -> describe(e) + e.actions().stateDelta()))
        .containsExactly("first{}", "typing{}", "typed{k=1}", "done{}")
        .inOrder();
    assertThat(storedWhenEmitReturned.get()).containsExactly("first", "typed").inOrder();
  }

  @Test
  public void emit_manyHelpersAtOnce_sendsEveryEventAndReturns() throws Exception {
    int helpers = 8;
    int callsPerHelper = 1000;
    ExecutorService pool = Executors.newFixedThreadPool(helpers);
    FunctionNode<Content, Object> fan =
        node(
            "fan",
            (ctx, message) -> {
              CountDownLatch start = new CountDownLatch(1);
              List<Future<?>> calls = new ArrayList<>();
              for (int h = 0; h < helpers; h++) {
                calls.add(
                    pool.submit(() -> {
                      start.await();
                      for (int i = 0; i < callsPerHelper; i++) {
                        // Partial calls do not wait, so they contend; the last one waits.
                        boolean partial = i < callsPerHelper - 1;
                        ctx.emit(Event.builder().partial(partial).content(text("e")).build());
                      }
                      return null;
                    }));
              }
              start.countDown();
              for (Future<?> call : calls) {
                call.get(10, SECONDS);
              }
              return "out";
            });

    RunResult result;
    try {
      result = run(chain(fan));
    } finally {
      pool.shutdownNow();
    }

    result.assertCompleted();
    assertThat(result.eventsAt("wf@1/fan@1")).hasSize(helpers * callsPerHelper + 1);
  }

  @Test
  public void bodyRunClose_whileACallHandsItsEventOn_waitsForTheCall() throws Exception {
    // Arrange: the subscriber holds the helper's event inside onNext, so its call is mid-send.
    FunctionNode.BodyRun run = new FunctionNode.BodyRun();
    CountDownLatch inOnNext = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    List<Object> received = new CopyOnWriteArrayList<>();
    Disposable unused =
        Flowable.<Object>create(
                emitter -> run.open(emitter.serialize()), BackpressureStrategy.BUFFER)
            .subscribe(item -> {
              received.add(item);
              inOnNext.countDown();
              Uninterruptibles.awaitUninterruptibly(release);
            });
    Event helperEvent = Event.builder().id("h").partial(true).content(text("h")).build();
    ExecutorService threads = Executors.newFixedThreadPool(2);
    try {
      Future<Boolean> call = threads.submit(() -> run.emit(helperEvent, event -> event));
      assertThat(inOnNext.await(10, SECONDS)).isTrue();

      CountDownLatch closeStarted = new CountDownLatch(1);
      Future<?> closing =
          threads.submit(() -> {
            closeStarted.countDown();
            run.close();
          });

      assertThat(closeStarted.await(10, SECONDS)).isTrue();
      assertThrows(TimeoutException.class, () -> closing.get(200, MILLISECONDS));
      release.countDown();
      closing.get(10, SECONDS);
      assertThat(call.get(10, SECONDS)).isTrue();
    } finally {
      release.countDown();
      threads.shutdownNow();
    }
    assertThat(received).containsExactly(helperEvent);
  }

  @Test
  public void emit_helpersStillCallingAsTheBodyReturns_sendEveryAcceptedEventBeforeTheOutput()
      throws Exception {
    // No test hook can stop a call between admission and send, so many calls race the return.
    int helperCount = 4;
    for (int round = 0; round < 20; round++) {
      ExecutorService helpers = Executors.newFixedThreadPool(helperCount);
      Set<String> accepted = ConcurrentHashMap.newKeySet();
      CountDownLatch started = new CountDownLatch(helperCount);
      List<Future<Boolean>> calls = new CopyOnWriteArrayList<>();
      AtomicBoolean returning = new AtomicBoolean();
      FunctionNode<Content, Object> racer =
          node(
              "racer",
              (ctx, message) -> {
                for (int h = 0; h < helperCount; h++) {
                  String prefix = "h" + h + "-";
                  calls.add(
                      helpers.submit(() -> {
                        started.countDown();
                        int admittedAfterReturn = 0;
                        for (int i = 0; !Thread.currentThread().isInterrupted(); i++) {
                          String sent = prefix + i;
                          try {
                            ctx.emit(Event.builder().partial(true).content(text(sent)).build());
                          } catch (IllegalStateException bodyReturned) {
                            return true;
                          }
                          accepted.add(sent);
                          // Many calls admitted after the return fail this test, not the heap.
                          if (returning.get() && ++admittedAfterReturn > 10_000) {
                            return false;
                          }
                        }
                        return false;
                      }));
                }
                assertThat(started.await(10, SECONDS)).isTrue();
                returning.set(true);
                return "out";
              });

      RunResult result;
      try {
        result = run(chain(racer));
        for (Future<Boolean> call : calls) {
          assertWithMessage("whether the body's return stopped the helper")
              .that(call.get(10, SECONDS))
              .isTrue();
        }
      } finally {
        helpers.shutdownNow();
      }

      List<String> sent = new ArrayList<>();
      result.eventsAt("wf@1/racer@1").forEach(event -> sent.add(describe(event)));
      assertThat(sent.get(sent.size() - 1)).isEqualTo("out");
      assertThat(sent).containsAtLeastElementsIn(accepted);
    }
  }

  @Test
  public void emit_bodyThrowsWhileAHelperEventWaitsToBeStored_sendsItBeforeTheFailure()
      throws Exception {
    // Arrange: "first" is being stored when the body throws.
    SlowStore store = new SlowStore(Schedulers.io(), Duration.ofMillis(300));
    ExecutorService helper = Executors.newSingleThreadExecutor();
    AtomicReference<Future<?>> first = new AtomicReference<>();
    FunctionNode<Content, Object> failing =
        node(
            "failing",
            (ctx, message) -> {
              first.set(helper.submit(() -> ctx.emit(text("first"))));
              assertThat(store.appendsStarted.tryAcquire(10, SECONDS)).isTrue();
              throw new IOException("down");
            });

    RunResult result;
    try {
      result = run(chain(failing), Schedulers.single(), store);
      first.get().get(5, SECONDS);
    } finally {
      helper.shutdownNow();
    }

    assertThat(result.eventsAt("wf@1/failing@1").stream().map(FunctionNodeTest::describe))
        .contains("first");
    assertThat(result.errorMessage("IOException")).isEqualTo("down");
  }

  @Test
  public void emit_afterTheBodyReturned_throwsIllegalState() {
    // A helper makes the late call, so an admitted call times out instead of hanging the test.
    ExecutorService helper = Executors.newSingleThreadExecutor();
    AtomicReference<Context> bodyContext = new AtomicReference<>();
    FunctionNode<Content, Object> reporter =
        node(
            "reporter",
            (ctx, message) -> {
              bodyContext.set(ctx);
              return null;
            });
    run(chain(reporter)).assertCompleted();

    ExecutionException error;
    try {
      Future<?> late = helper.submit(() -> bodyContext.get().emit(text("late")));
      error = assertThrows(ExecutionException.class, () -> late.get(10, SECONDS));
    } finally {
      helper.shutdownNow();
    }

    assertThat(error).hasCauseThat().isInstanceOf(IllegalStateException.class);
    assertThat(error)
        .hasCauseThat()
        .hasMessageThat()
        .contains("works only while the FunctionNode body of this context's node runs");
  }

  @Test
  public void runNode_underItsContextAfterTheBodyReturned_failsWithIllegalState() {
    // A helper makes the late run, so a run that hangs times out instead of hanging the test.
    ExecutorService helper = Executors.newSingleThreadExecutor();
    AtomicReference<Context> bodyContext = new AtomicReference<>();
    AtomicInteger runs = new AtomicInteger();
    FunctionNode<Content, Object> reporter =
        node(
            "reporter",
            (ctx, message) -> {
              if (runs.incrementAndGet() == 1) {
                bodyContext.set(ctx);
                return null;
              }
              ctx.emit(text("late"));
              return "late out";
            });
    run(chain(reporter)).assertCompleted();

    ExecutionException error;
    try {
      Future<?> late =
          helper.submit(() ->
              reporter.runNode(bodyContext.get(), text("again")).ignoreElements().blockingAwait());
      error = assertThrows(ExecutionException.class, () -> late.get(10, SECONDS));
    } finally {
      helper.shutdownNow();
    }

    assertThat(error).hasCauseThat().isInstanceOf(IllegalStateException.class);
    assertThat(error)
        .hasCauseThat()
        .hasMessageThat()
        .contains("runs only through the workflow runner");
  }

  @Test
  public void runNode_underTheContextOfARunThatAskedForConfirmation_failsWithIllegalState() {
    // The first run asks and never starts its body. A late run under its context must not run.
    ExecutorService helper = Executors.newSingleThreadExecutor();
    AtomicReference<Context> askingContext = new AtomicReference<>();
    FunctionNode<Content, Object> pay =
        FunctionNodes.builder(Content.class, Object.class)
            .name("pay")
            .requireConfirmation((ctx, message) -> {
              boolean first = askingContext.get() == null;
              askingContext.compareAndSet(null, ctx);
              return first;
            })
            .body((ctx, message) -> {
              ctx.emit(text("charging"));
              return "paid";
            })
            .build();
    RunResult asked = run(chain(pay));
    asked.assertCompleted();
    assertThat(confirmationRequests(asked.events())).hasSize(1);

    ExecutionException error;
    try {
      Future<?> late =
          helper.submit(() ->
              pay.runNode(askingContext.get(), text("again")).ignoreElements().blockingAwait());
      error = assertThrows(ExecutionException.class, () -> late.get(10, SECONDS));
    } finally {
      helper.shutdownNow();
    }

    assertThat(error).hasCauseThat().isInstanceOf(IllegalStateException.class);
    assertThat(error)
        .hasCauseThat()
        .hasMessageThat()
        .contains("runs only through the workflow runner");
  }

  @Test
  public void runNode_fromItsConfirmationPredicate_failsAndTheNodeRunsOn() {
    // Arrange: the predicate runs the node itself before the node's own body starts.
    AtomicReference<FunctionNode<Content, Object>> self = new AtomicReference<>();
    AtomicReference<IllegalStateException> nestedError = new AtomicReference<>();
    AtomicInteger predicateCalls = new AtomicInteger();
    FunctionNode<Content, Object> pay =
        FunctionNodes.builder(Content.class, Object.class)
            .name("pay")
            .requireConfirmation((ctx, message) -> {
              if (predicateCalls.incrementAndGet() > 1) {
                return false; // Reached only if the nested run starts.
              }
              nestedError.set(
                  assertThrows(
                      IllegalStateException.class,
                      () ->
                          self.get()
                              .runNode(ctx, text("nested"))
                              .ignoreElements()
                              .blockingAwait()));
              return false;
            })
            .body((ctx, message) -> {
              // A nested run that ran anyway would wait here for a store that never comes.
              if (!message.text().equals("nested")) {
                ctx.emit(text("charging"));
              }
              return "paid";
            })
            .build();
    self.set(pay);

    RunResult result = run(chain(pay));

    result.assertCompleted();
    assertThat(nestedError.get()).hasMessageThat().contains("call ctx.runNode");
    assertThat(result.eventsAt("wf@1/pay@1").stream().map(FunctionNodeTest::describe))
        .containsExactly("charging", "paid")
        .inOrder();
  }

  @Test
  public void emit_fromAChildRunWithCtxRunNode_sendsUnderTheChildsPath() {
    FunctionNode<Content, Object> child =
        node(
            "child",
            (ctx, message) -> {
              ctx.emit(text("child working"));
              return "child out";
            });
    FunctionNode<Content, Object> parent =
        FunctionNodes.builder(Content.class, Object.class)
            .name("parent")
            .rerunOnResume(true)
            .body((ctx, message) -> {
              ctx.emit(text("parent working"));
              return ctx.runNode(child, message).blockingGet();
            })
            .build();

    RunResult result = run(chain(parent));

    result.assertCompleted();
    assertThat(result.eventsAt("wf@1/parent@1/child@1").stream().map(FunctionNodeTest::describe))
        .containsExactly("child working", "child out")
        .inOrder();
    assertThat(result.eventsAt("wf@1/parent@1").stream().map(FunctionNodeTest::describe))
        .containsExactly("parent working", "child out")
        .inOrder();
  }

  @Test
  public void emit_fromTheConfirmationPredicate_throwsIllegalState() {
    FunctionNode<Content, String> transfer =
        transfer(new AtomicInteger())
            .requireConfirmation((ctx, message) -> {
              ctx.emit(text("checking"));
              return false;
            })
            .build();

    RunResult result = run(chain(transfer));

    assertThat(result.errorMessage("IllegalStateException"))
        .contains("works only while the FunctionNode body of this context's node runs");
  }

  @Test
  public void emit_helperInterruptedWhileWaiting_throwsCancellationAndStaysInterrupted()
      throws Exception {
    // Arrange: the store never finishes a node event, so the helper's call waits.
    SlowStore store = new SlowStore(Schedulers.io(), Duration.ofHours(1));
    ExecutorService helper = Executors.newSingleThreadExecutor();
    AtomicReference<Context> bodyContext = new AtomicReference<>();
    CountDownLatch started = new CountDownLatch(1);
    CountDownLatch released = new CountDownLatch(1);
    AtomicReference<Throwable> thrown = new AtomicReference<>();
    AtomicBoolean interruptedAfter = new AtomicBoolean();
    FunctionNode<Content, Object> waiter =
        node(
            "waiter",
            (ctx, message) -> {
              bodyContext.set(ctx);
              started.countDown();
              assertThat(Uninterruptibles.awaitUninterruptibly(released, 10, SECONDS)).isTrue();
              return "dropped";
            });
    Runner runner = runner(chain(waiter), /* scheduler= */ null, store);
    Session session = runner.sessionService().createSession(APP, USER).blockingGet();
    Disposable run = runner.runAsync(USER, session.id(), text("go")).subscribe();
    try {
      assertThat(started.await(10, SECONDS)).isTrue();
      Future<?> call =
          helper.submit(() -> {
            try {
              bodyContext.get().emit(text("h"));
            } catch (Throwable t) {
              thrown.set(t);
              interruptedAfter.set(Thread.currentThread().isInterrupted());
            }
          });
      assertThat(store.appendsStarted.tryAcquire(10, SECONDS)).isTrue();

      helper.shutdownNow(); // Interrupts the waiting helper.

      call.get(10, SECONDS);
    } finally {
      released.countDown();
      run.dispose();
      helper.shutdownNow();
    }
    assertThat(thrown.get()).isInstanceOf(CancellationException.class);
    assertThat(interruptedAfter.get()).isTrue();
  }

  @Test
  public void emit_duplicateIdWhileTheFirstCallWaits_throwsIllegalArgument() throws Exception {
    // Arrange: the store never finishes a node event, so the first call waits until the cancel.
    SlowStore store = new SlowStore(Schedulers.io(), Duration.ofHours(1));
    ExecutorService helper = Executors.newSingleThreadExecutor();
    AtomicReference<Context> bodyContext = new AtomicReference<>();
    FunctionNode<Content, Object> stuck =
        node(
            "stuck",
            (ctx, message) -> {
              bodyContext.set(ctx);
              ctx.emit(Event.builder().id("x").content(text("stuck")).build());
              return "dropped";
            });
    Runner runner = runner(chain(stuck), /* scheduler= */ null, store);
    Session session = runner.sessionService().createSession(APP, USER).blockingGet();
    Disposable run = runner.runAsync(USER, session.id(), text("go")).subscribe();
    ExecutionException error;
    try {
      assertThat(store.appendsStarted.tryAcquire(10, SECONDS)).isTrue();
      Future<?> duplicate =
          helper.submit(
              () -> bodyContext.get().emit(Event.builder().id("x").content(text("again")).build()));
      error = assertThrows(ExecutionException.class, () -> duplicate.get(10, SECONDS));
    } finally {
      run.dispose();
      helper.shutdownNow();
    }

    assertThat(error).hasCauseThat().isInstanceOf(IllegalArgumentException.class);
    assertThat(error)
        .hasCauseThat()
        .hasMessageThat()
        .contains("still waits on an event with this ID");
  }

  @Test
  public void emit_eventWithOutput_throwsIllegalArgument() {
    AtomicReference<IllegalArgumentException> error = new AtomicReference<>();
    FunctionNode<Content, Object> eager =
        node(
            "eager",
            (ctx, message) -> {
              error.set(
                  assertThrows(
                      IllegalArgumentException.class,
                      () -> ctx.emit(Event.builder().output("too soon").build())));
              return "done";
            });

    run(chain(eager)).assertCompleted();

    assertThat(error.get()).hasMessageThat().contains("return the value from the body");
  }

  @Test
  public void builder_withoutAName_failsAtBuild() {
    FunctionNode.Builder<String, String> builder =
        FunctionNodes.builder(String.class, String.class).body((ctx, text) -> text);

    IllegalStateException error = assertThrows(IllegalStateException.class, builder::build);

    assertThat(error).hasMessageThat().contains("requires name");
  }

  @Test
  public void builder_optionalProperties_areTheNodesProperties() {
    NodeConfig config = NodeConfig.builder().timeout(Duration.ofSeconds(5)).build();
    Schema schema = Schema.builder().type("STRING").build();

    FunctionNode<String, String> node =
        FunctionNodes.builder(String.class, String.class)
            .name("node")
            .description("Echoes its input.")
            .rerunOnResume(true)
            .waitForOutput(true)
            .config(config)
            .inputSchema(schema)
            .outputSchema(schema)
            .stateSchema(schema)
            .body((ctx, text) -> text)
            .build();

    assertThat(node.description()).isEqualTo("Echoes its input.");
    assertThat(node.rerunOnResume()).isTrue();
    assertThat(node.waitForOutput()).isTrue();
    assertThat(node.config()).isEqualTo(config);
    assertThat(node.inputSchema()).hasValue(schema);
    assertThat(node.outputSchema()).hasValue(schema);
    assertThat(node.stateSchema()).hasValue(schema);
  }

  @Test
  public void toBuilder_copy_keepsEveryProperty() {
    Schema schema = Schema.builder().type("STRING").build();
    FunctionNode<String, String> node =
        FunctionNodes.builder(String.class, String.class)
            .name("node")
            .description("Echoes its input.")
            .rerunOnResume(true)
            .waitForOutput(true)
            .config(NodeConfig.builder().timeout(Duration.ofSeconds(5)).build())
            .inputSchema(schema)
            .outputSchema(schema)
            .stateSchema(schema)
            .body((ctx, text) -> text)
            .build();

    FunctionNode<String, String> copy = node.toBuilder().build();

    assertThat(copy.name()).isEqualTo(node.name());
    assertThat(copy.description()).isEqualTo(node.description());
    assertThat(copy.rerunOnResume()).isTrue();
    assertThat(copy.waitForOutput()).isTrue();
    assertThat(copy.config()).isEqualTo(node.config());
    assertThat(copy.inputSchema()).isEqualTo(node.inputSchema());
    assertThat(copy.outputSchema()).isEqualTo(node.outputSchema());
    assertThat(copy.stateSchema()).isEqualTo(node.stateSchema());
  }

  @Test
  public void of_reusableBodyOfWiderTypes_bindsWithoutAnAdapter() {
    NodeBody<Object, String> done = (ctx, input) -> "done";
    FunctionNode<Content, Object> node =
        FunctionNodes.of("done", Content.class, Object.class, done);

    RunResult result = run(chain(node));

    result.assertCompleted();
    assertThat(result.outputAt("wf@1/done@1")).isEqualTo("done");
  }

  @Test
  public void of_bigIntegerOutput_equalsItsStoredJsonForm() {
    BigInteger big = new BigInteger("123456789012345678901234567890");
    FunctionNode<Content, BigInteger> node =
        FunctionNodes.of("big", Content.class, BigInteger.class, (ctx, message) -> big);

    RunResult result = run(chain(node));

    result.assertCompleted();
    assertThat(result.outputAt("wf@1/big@1")).isEqualTo(big);
    assertThat(result.outputAt("wf@1/big@1")).isEqualTo(result.storedOutputAt("wf@1/big@1"));
  }

  @Test
  public void of_bigDecimalOutput_isTheDoubleItsStoredJsonFormHolds() {
    FunctionNode<Content, BigDecimal> node =
        FunctionNodes.of(
            "decimal", Content.class, BigDecimal.class, (ctx, message) -> new BigDecimal("0.1"));

    RunResult result = run(chain(node));

    result.assertCompleted();
    assertThat(result.outputAt("wf@1/decimal@1")).isEqualTo(0.1);
    assertThat(result.outputAt("wf@1/decimal@1"))
        .isEqualTo(result.storedOutputAt("wf@1/decimal@1"));
  }

  @Test
  public void of_floatOutput_equalsItsStoredJsonForm() {
    FunctionNode<Content, Float> node =
        FunctionNodes.of("float", Content.class, Float.class, (ctx, message) -> 0.1f);

    RunResult result = run(chain(node));

    result.assertCompleted();
    assertThat(result.outputAt("wf@1/float@1")).isEqualTo(0.1);
    assertThat(result.outputAt("wf@1/float@1")).isEqualTo(result.storedOutputAt("wf@1/float@1"));
  }

  @Test
  public void of_nonFiniteOutput_failsTheNode() {
    FunctionNode<Content, Double> node =
        FunctionNodes.of("nan", Content.class, Double.class, (ctx, message) -> Double.NaN);

    RunResult result = run(chain(node));

    assertThat(result.errorMessage("IllegalArgumentException"))
        .isEqualTo("output of node 'nan' holds a NaN or infinite number, which JSON lacks.");
  }

  @Test
  public void of_outputThatWritesNull_failsTheNodeNamingThePort() {
    FunctionNode<Content, Object> node =
        FunctionNodes.of("empty", Content.class, Object.class, (ctx, message) -> Optional.empty());

    RunResult result = run(chain(node));

    assertThat(result.errorMessage("IllegalArgumentException"))
        .isEqualTo("output of node 'empty' writes null as java.lang.Object.");
  }

  @Test
  public void of_genaiOutputWithoutAJsonForm_failsTheNodeWithoutQuotingTheValue() {
    FunctionNode<Content, Schema> node =
        FunctionNodes.of(
            "schema",
            Content.class,
            Schema.class,
            (ctx, message) -> Schema.builder().example(new Object()).build());

    RunResult result = run(chain(node));

    assertThat(result.errorMessage("IllegalArgumentException"))
        .isEqualTo("output of node 'schema' has no JSON form as com.google.genai.types.Schema.");
  }

  @Test
  public void of_partPort_readsThePartLiveAndFromTheStoredJsonForm() {
    FunctionNode<Content, Part> makePart =
        FunctionNodes.of("make_part", Content.class, Part.class, (ctx, m) -> Part.fromText("hi"));
    FunctionNode<Part, String> read =
        FunctionNodes.of("read", Part.class, String.class, (ctx, part) -> part.text().get());
    RunResult live = run(chain(makePart, read));
    Node replay = emitter("make_part", live.storedOutputAt("wf@1/make_part@1"));

    RunResult fromStored = run(chain(replay, read));

    live.assertCompleted();
    fromStored.assertCompleted();
    assertThat(live.outputAt("wf@1/read@1")).isEqualTo("hi");
    assertThat(fromStored.outputAt("wf@1/read@1")).isEqualTo("hi");
  }

  @Test
  public void of_videoMetadataPort_readsItsDurationLiveAndFromTheStoredJsonForm() {
    FunctionNode<Content, VideoMetadata> makeMetadata =
        FunctionNodes.of(
            "make_metadata",
            Content.class,
            VideoMetadata.class,
            (ctx, m) -> VideoMetadata.builder().startOffset(Duration.ofSeconds(3)).build());
    FunctionNode<VideoMetadata, String> read =
        FunctionNodes.of(
            "read",
            VideoMetadata.class,
            String.class,
            (ctx, metadata) -> metadata.startOffset().get().toString());
    RunResult live = run(chain(makeMetadata, read));
    Node replay = emitter("make_metadata", live.storedOutputAt("wf@1/make_metadata@1"));

    RunResult fromStored = run(chain(replay, read));

    live.assertCompleted();
    fromStored.assertCompleted();
    // genai writes a duration as "3s".
    assertThat(live.outputAt("wf@1/make_metadata@1"))
        .isEqualTo(ImmutableMap.of("startOffset", "3s"));
    assertThat(live.outputAt("wf@1/read@1")).isEqualTo("PT3S");
    assertThat(fromStored.outputAt("wf@1/read@1")).isEqualTo("PT3S");
  }

  @Test
  public void of_contentArrayPort_readsTheContentsLiveAndFromTheStoredJsonForm() {
    FunctionNode<Content, Content[]> makeContents =
        FunctionNodes.of(
            "make_contents",
            Content.class,
            Content[].class,
            (ctx, m) -> new Content[] {Content.fromParts(Part.fromText("a")), m});
    FunctionNode<Content[], String> read =
        FunctionNodes.of(
            "read",
            Content[].class,
            String.class,
            (ctx, contents) -> contents[0].text() + contents[1].text());
    RunResult live = run(chain(makeContents, read));
    Node replay = emitter("make_contents", live.storedOutputAt("wf@1/make_contents@1"));

    RunResult fromStored = run(chain(replay, read));

    live.assertCompleted();
    fromStored.assertCompleted();
    assertThat(live.outputAt("wf@1/read@1")).isEqualTo("ago");
    assertThat(fromStored.outputAt("wf@1/read@1")).isEqualTo("ago");
  }

  @Test
  public void of_recordWithAContentField_readsTheRecordLiveAndFromTheStoredJsonForm() {
    FunctionNode<Content, Reply> makeReply =
        FunctionNodes.of(
            "make_reply", Content.class, Reply.class, (ctx, message) -> new Reply("r1", message));
    FunctionNode<Reply, String> read =
        FunctionNodes.of(
            "read", Reply.class, String.class, (ctx, reply) -> reply.id() + reply.content().text());
    RunResult live = run(chain(makeReply, read));
    Node replay = emitter("make_reply", live.storedOutputAt("wf@1/make_reply@1"));

    RunResult fromStored = run(chain(replay, read));

    live.assertCompleted();
    fromStored.assertCompleted();
    assertThat(live.outputAt("wf@1/read@1")).isEqualTo("r1go");
    assertThat(fromStored.outputAt("wf@1/read@1")).isEqualTo("r1go");
  }

  @Test
  public void of_primitivePortAfterANodeWithoutOutput_failsWithAValidationError() {
    FunctionNode<Content, Void> silent =
        FunctionNodes.of("silent", Content.class, Void.class, (ctx, message) -> null);
    FunctionNode<Integer, Integer> increment =
        FunctionNodes.of("increment", int.class, Integer.class, (ctx, n) -> n + 1);

    RunResult result = run(chain(silent, increment));

    assertThat(result.errorMessage("NodeInputValidationException"))
        .isEqualTo(
            "validation error: input of node 'increment' does not accept null (expected int).");
  }

  @Test
  public void of_intPortFedAFraction_failsWithAValidationError() {
    FunctionNode<Integer, Integer> increment =
        FunctionNodes.of("increment", int.class, Integer.class, (ctx, n) -> n + 1);

    RunResult result = run(chain(emitter("make", 2.5), increment));

    assertThat(result.errorMessage("NodeInputValidationException"))
        .contains("input of node 'increment'");
  }

  @Test
  public void of_bigIntegerPortFedAWholeFloat_readsItExactly() {
    FunctionNode<BigInteger, String> read =
        FunctionNodes.of("read", BigInteger.class, String.class, (ctx, n) -> n.toString());

    RunResult whole = run(chain(emitter("make", 3.0), read));
    RunResult exponent = run(chain(emitter("make", new BigDecimal("3e2")), read));
    RunResult thousandDigits = run(chain(emitter("make", new BigDecimal("1e999")), read));

    assertThat(whole.outputAt("wf@1/read@1")).isEqualTo("3");
    assertThat(exponent.outputAt("wf@1/read@1")).isEqualTo("300");
    assertThat(thousandDigits.outputAt("wf@1/read@1")).isEqualTo("1" + "0".repeat(999));
  }

  @Test
  public void of_bigIntegerPortFedAFractionOrMoreThanAThousandDigits_failsWithAValidationError() {
    FunctionNode<BigInteger, String> read =
        FunctionNodes.of("read", BigInteger.class, String.class, (ctx, n) -> n.toString());

    RunResult fraction = run(chain(emitter("make", 2.5), read));
    RunResult thousandAndOneDigits = run(chain(emitter("make", new BigDecimal("1e1000")), read));

    assertThat(fraction.errorMessage("NodeInputValidationException"))
        .contains("input of node 'read'");
    assertThat(thousandAndOneDigits.errorMessage("NodeInputValidationException"))
        .contains("input of node 'read'");
  }

  @Test
  public void of_wholeNumberPortsFedAHugeExponent_failWithAValidationError() {
    FunctionNode<Long, Long> longPort =
        FunctionNodes.of("read", Long.class, Long.class, (ctx, n) -> n);
    FunctionNode<BigInteger, BigInteger> bigPort =
        FunctionNodes.of("read", BigInteger.class, BigInteger.class, (ctx, n) -> n);
    BigDecimal huge = new BigDecimal("1e30000000");

    RunResult asLong = run(chain(emitter("make", huge), longPort));
    RunResult asBigInteger = run(chain(emitter("make", huge), bigPort));

    assertThat(asLong.errorMessage("NodeInputValidationException"))
        .contains("input of node 'read'");
    assertThat(asBigInteger.errorMessage("NodeInputValidationException"))
        .contains("input of node 'read'");
  }

  @Test
  public void of_intPortFedAWholeFloat_readsTheWholeNumber() {
    FunctionNode<Integer, Integer> increment =
        FunctionNodes.of("increment", int.class, Integer.class, (ctx, n) -> n + 1);

    RunResult result = run(chain(emitter("make", 2.0), increment));

    result.assertCompleted();
    assertThat(result.outputAt("wf@1/increment@1")).isEqualTo(3);
  }

  @Test
  public void of_recordPortFedAFractionalQuantity_failsWithAValidationError() {
    FunctionNode<Order, String> describe =
        FunctionNodes.of("describe", Order.class, String.class, (ctx, order) -> order.id());

    RunResult result =
        run(chain(emitter("make", ImmutableMap.of("id", "a1", "quantity", 2.5)), describe));

    assertThat(result.errorMessage("NodeInputValidationException"))
        .contains("input of node 'describe'");
  }

  @Test
  public void of_recordPortFedAWholeFloatQuantity_readsTheWholeNumber() {
    FunctionNode<Order, String> describe =
        FunctionNodes.of(
            "describe",
            Order.class,
            String.class,
            (ctx, order) -> order.id() + " x" + order.quantity());

    RunResult result =
        run(chain(emitter("make", ImmutableMap.of("id", "a1", "quantity", 2.0)), describe));

    result.assertCompleted();
    assertThat(result.outputAt("wf@1/describe@1")).isEqualTo("a1 x2");
  }

  @Test
  public void of_recordWithANumberFieldFedAFraction_keepsTheFraction() {
    FunctionNode<Price, String> describe =
        FunctionNodes.of(
            "describe", Price.class, String.class, (ctx, price) -> "amount " + price.amount());

    RunResult result = run(chain(emitter("make", ImmutableMap.of("amount", 2.5)), describe));

    result.assertCompleted();
    assertThat(result.outputAt("wf@1/describe@1")).isEqualTo("amount 2.5");
  }

  @Test
  public void of_recordPortFedAMapWithoutARequiredKey_failsWithAValidationError() {
    FunctionNode<Order, String> describe =
        FunctionNodes.of("describe", Order.class, String.class, (ctx, order) -> order.id());

    RunResult withoutId = run(chain(emitter("make", ImmutableMap.of("quantity", 3)), describe));
    RunResult withoutQuantity = run(chain(emitter("make", ImmutableMap.of("id", "a1")), describe));

    String expected =
        "validation error: input of node 'describe' does not match " + Order.class.getName() + ".";
    assertThat(withoutId.errorMessage("NodeInputValidationException")).isEqualTo(expected);
    assertThat(withoutQuantity.errorMessage("NodeInputValidationException")).isEqualTo(expected);
  }

  @Test
  public void of_recordPortFedANullForAPrimitive_failsWithAValidationError() {
    Map<String, @Nullable Object> nullQuantity = new HashMap<>();
    nullQuantity.put("id", "a1");
    nullQuantity.put("quantity", null);
    FunctionNode<Order, String> describe =
        FunctionNodes.of("describe", Order.class, String.class, (ctx, order) -> order.id());

    RunResult result = run(chain(emitter("make", nullQuantity), describe));

    assertThat(result.errorMessage("NodeInputValidationException"))
        .isEqualTo(
            "validation error: input of node 'describe' does not match "
                + Order.class.getName()
                + ".");
  }

  @Test
  public void of_recordPortFedAMapWithoutOptionalAndNullableKeys_readsEmptyAndNull() {
    FunctionNode<Ticket, String> describe =
        FunctionNodes.of(
            "describe",
            Ticket.class,
            String.class,
            (ctx, ticket) -> ticket.id() + " " + ticket.tag() + " " + ticket.note());

    RunResult result = run(chain(emitter("make", ImmutableMap.of("id", "t1")), describe));

    result.assertCompleted();
    assertThat(result.outputAt("wf@1/describe@1")).isEqualTo("t1 Optional.empty null");
  }

  @Test
  public void of_recordPortFedAMapWithoutAnIgnoredKey_readsItsDefault() {
    FunctionNode<Badge, String> describe =
        FunctionNodes.of(
            "describe", Badge.class, String.class, (ctx, badge) -> badge.id() + " " + badge.rank());

    RunResult result = run(chain(emitter("make", ImmutableMap.of("id", "b1")), describe));

    result.assertCompleted();
    assertThat(result.outputAt("wf@1/describe@1")).isEqualTo("b1 0");
  }

  @Test
  public void of_recordOutputOmittingANullKey_readsBackInTheSameType() {
    FunctionNode<Content, Parcel> make =
        FunctionNodes.of("make", Content.class, Parcel.class, (ctx, m) -> new Parcel("p1", null));
    FunctionNode<Parcel, String> describe =
        FunctionNodes.of(
            "describe", Parcel.class, String.class, (ctx, p) -> p.id() + " " + p.note());

    RunResult result = run(chain(make, describe));

    result.assertCompleted();
    assertThat(result.outputAt("wf@1/make@1")).isEqualTo(ImmutableMap.of("id", "p1"));
    assertThat(result.outputAt("wf@1/describe@1")).isEqualTo("p1 null");
  }

  @Test
  public void of_classPortFedAMapWithoutAKeyItNeverWrites_readsNull() {
    FunctionNode<Stamp, String> describe =
        FunctionNodes.of(
            "describe", Stamp.class, String.class, (ctx, st) -> st.getCode() + " " + st.secret);

    RunResult result = run(chain(emitter("make", ImmutableMap.of("code", "s1")), describe));

    result.assertCompleted();
    assertThat(result.outputAt("wf@1/describe@1")).isEqualTo("s1 null");
  }

  @Test
  public void of_recordPortFedAMapWithoutAKeyMarkedNotRequired_readsNull() {
    FunctionNode<Coupon, String> describe =
        FunctionNodes.of(
            "describe", Coupon.class, String.class, (ctx, c) -> c.code() + " " + c.owner());

    RunResult result = run(chain(emitter("make", ImmutableMap.of("code", "c1")), describe));

    result.assertCompleted();
    assertThat(result.outputAt("wf@1/describe@1")).isEqualTo("c1 null");
  }

  @Test
  public void of_recordPortFedAMapWithoutADeclarationNullableKey_readsNull() {
    FunctionNode<Label, String> describe =
        FunctionNodes.of(
            "describe", Label.class, String.class, (ctx, l) -> l.text() + " " + l.hint());

    RunResult result = run(chain(emitter("make", ImmutableMap.of("text", "l1")), describe));

    result.assertCompleted();
    assertThat(result.outputAt("wf@1/describe@1")).isEqualTo("l1 null");
  }

  @Test
  public void of_localeAndUriWrittenAsEmptyStrings_readBackInTheSameType() {
    FunctionNode<Content, Locale> makeLocale =
        FunctionNodes.of("make", Content.class, Locale.class, (ctx, m) -> Locale.ROOT);
    FunctionNode<Locale, Boolean> isRoot =
        FunctionNodes.of("check", Locale.class, Boolean.class, (ctx, l) -> l.equals(Locale.ROOT));
    FunctionNode<Content, URI> makeUri =
        FunctionNodes.of("make", Content.class, URI.class, (ctx, m) -> URI.create(""));
    FunctionNode<URI, Boolean> isEmpty =
        FunctionNodes.of("check", URI.class, Boolean.class, (ctx, u) -> u.toString().isEmpty());

    RunResult locale = run(chain(makeLocale, isRoot));
    RunResult uri = run(chain(makeUri, isEmpty));

    locale.assertCompleted();
    uri.assertCompleted();
    assertThat(locale.outputAt("wf@1/make@1")).isEqualTo("");
    assertThat(locale.outputAt("wf@1/check@1")).isEqualTo(true);
    assertThat(uri.outputAt("wf@1/make@1")).isEqualTo("");
    assertThat(uri.outputAt("wf@1/check@1")).isEqualTo(true);
  }

  @Test
  public void of_intPortFedAnEmptyString_failsWithAValidationError() {
    FunctionNode<Integer, Integer> increment =
        FunctionNodes.of("increment", int.class, Integer.class, (ctx, n) -> n + 1);

    RunResult result = run(chain(emitter("make", ""), increment));

    assertThat(result.errorMessage("NodeInputValidationException"))
        .isEqualTo("validation error: input of node 'increment' does not match java.lang.Integer.");
  }

  @Test
  public void of_intPortFedAValueThatConvertsToNull_failsWithAValidationError() {
    FunctionNode<Integer, Integer> increment =
        FunctionNodes.of("increment", int.class, Integer.class, (ctx, n) -> n + 1);

    RunResult result = run(chain(emitter("make", Optional.empty()), increment));

    assertThat(result.errorMessage("NodeInputValidationException"))
        .isEqualTo(
            "validation error: input of node 'increment' does not accept null (expected int).");
  }

  @Test
  public void of_textFedANumberOrBoolean_failsWithAValidationError() {
    FunctionNode<String, String> echo =
        FunctionNodes.of("echo", String.class, String.class, (ctx, text) -> text);
    FunctionNode<Order, String> describe =
        FunctionNodes.of("describe", Order.class, String.class, (ctx, order) -> order.id());

    RunResult number = run(chain(emitter("make", 42), echo));
    RunResult bool =
        run(chain(emitter("make", ImmutableMap.of("id", true, "quantity", 3)), describe));

    assertThat(number.errorMessage("NodeInputValidationException"))
        .isEqualTo("validation error: input of node 'echo' does not match java.lang.String.");
    assertThat(bool.errorMessage("NodeInputValidationException"))
        .isEqualTo(
            "validation error: input of node 'describe' does not match "
                + Order.class.getName()
                + ".");
  }

  @Test
  @SuppressWarnings({"rawtypes", "unchecked"}) // A Class port for a map is raw.
  public void of_bodyMutatingItsMapInput_failsAndLeavesThePredecessorsOutput() {
    FunctionNode<Content, Object> makeParams =
        FunctionNodes.of(
            "make_params", Content.class, Object.class, (ctx, m) -> ImmutableMap.of("a", 1));
    FunctionNode<Map, String> mutate =
        FunctionNodes.of(
            "mutate",
            Map.class,
            String.class,
            (ctx, params) -> {
              params.put("b", 2);
              return "mutated";
            });

    RunResult result = run(chain(makeParams, mutate));

    assertThat(result.errorMessage("UnsupportedOperationException")).isEmpty();
    assertThat(result.outputAt("wf@1/make_params@1")).isEqualTo(ImmutableMap.of("a", 1));
  }

  @Test
  @SuppressWarnings({"rawtypes", "unchecked"}) // A Class port for a map is raw.
  public void of_bodyMutatingAListInItsInput_failsAndLeavesThePredecessorsOutput() {
    FunctionNode<Content, Object> makeParams =
        FunctionNodes.of(
            "make_params",
            Content.class,
            Object.class,
            (ctx, m) -> ImmutableMap.of("items", ImmutableList.of(1)));
    FunctionNode<Map, String> mutate =
        FunctionNodes.of(
            "mutate",
            Map.class,
            String.class,
            (ctx, params) -> {
              ((List) params.get("items")).add(2);
              return "mutated";
            });

    RunResult result = run(chain(makeParams, mutate));

    assertThat(result.errorMessage("UnsupportedOperationException")).isEmpty();
    assertThat(result.outputAt("wf@1/make_params@1"))
        .isEqualTo(ImmutableMap.of("items", ImmutableList.of(1)));
  }

  @Test
  public void of_bodyReturningARequestInput_failsTheNode() {
    FunctionNode<Content, Object> ask =
        FunctionNodes.of(
            "ask",
            Content.class,
            Object.class,
            (ctx, message) -> RequestInput.builder().interruptId("ask_1").build());

    RunResult result = run(chain(ask));

    assertThat(result.errorMessage("IllegalArgumentException"))
        .isEqualTo(
            "node 'ask' returned a RequestInput, which a NodeBody cannot send; call"
                + " FunctionNodes.requestInput(...) instead.");
  }

  @Test
  @SuppressWarnings("CatchingUnchecked") // Bodies often catch Exception.
  public void requestInput_caughtAsException_stillPausesTheNode() {
    FunctionNode<Content, String> asker =
        FunctionNodes.of(
            "asker",
            Content.class,
            String.class,
            (ctx, message) -> {
              try {
                return FunctionNodes.requestInput("ok_1", "ok?");
              } catch (Exception e) {
                return "swallowed";
              }
            });
    WorkflowSession session = new WorkflowSession(chain(asker, captureInput("reply")));

    ImmutableList<Event> paused = session.turn(go());
    ImmutableList<Event> events = session.turn(requestResult("ok_1", "yes"));

    assertThat(WorkflowResumeTesting.pathsOf(paused)).doesNotContain("wf@1/reply@1");
    assertThat(replyInput(events)).isEqualTo("yes");
  }

  @Test
  public void requestInput_fromACustomNode_asksAndOutputsTheAnswer() {
    Node asker =
        new TestNode(
            "asker",
            (ctx, input) -> Flowable.fromCallable(() -> FunctionNodes.requestInput("ok_1")));
    WorkflowSession session = new WorkflowSession(chain(asker, captureInput("reply")));

    ImmutableList<Event> paused = session.turn(go());
    ImmutableList<Event> events = session.turn(requestResult("ok_1", "yes"));

    assertThat(WorkflowResumeTesting.pathsOf(paused)).doesNotContain("wf@1/reply@1");
    assertThat(replyInput(events)).isEqualTo("yes");
  }

  @Test
  public void requestInput_caughtAsThrowable_doesNotAskAndOutputsTheFallback() {
    FunctionNode<Content, String> asker =
        FunctionNodes.of(
            "asker",
            Content.class,
            String.class,
            (ctx, message) -> {
              try {
                return FunctionNodes.requestInput("ok_1", "ok?");
              } catch (Throwable t) {
                return "fallback";
              }
            });

    ImmutableList<Event> events =
        new WorkflowSession(chain(asker, captureInput("reply"))).turn(go());

    assertThat(WorkflowResumeTesting.requests(events)).isEmpty();
    assertThat(replyInput(events)).isEqualTo("fallback");
  }

  @Test
  public void requestInput_recordPayloadWithADate_sendsTheDateAsText() {
    FunctionNode<Content, String> asker =
        FunctionNodes.of(
            "asker",
            Content.class,
            String.class,
            (ctx, message) ->
                FunctionNodes.requestInput(
                    "day_1", "Approve?", new Leave(LocalDate.of(2026, 12, 24))));

    ImmutableList<Event> paused = new WorkflowSession(chain(asker)).turn(go());

    assertThat(onlyRequest(paused).args().orElseThrow())
        .containsEntry(RequestInput.PAYLOAD_KEY, ImmutableMap.of("day", "2026-12-24"));
  }

  @Test
  public void requestInput_messageAndResponseSchema_sendsTheMessageAndChecksTheAnswer() {
    FunctionNode<Content, Object> asker =
        FunctionNodes.of(
            "asker",
            Content.class,
            Object.class,
            (ctx, message) ->
                FunctionNodes.requestInput(
                    "age_1", "How old?", /* payload= */ null, WorkflowResumeTesting.AGE_SCHEMA));
    WorkflowSession session = new WorkflowSession(chain(asker, captureInput("reply")));

    ImmutableList<Event> paused = session.turn(go());
    WorkflowResumeTesting.FailedTurn turn =
        session.failingTurn(requestAnswer("age_1", ImmutableMap.of("age", "old")));

    assertThat(onlyRequest(paused).args().orElseThrow())
        .containsEntry(RequestInput.MESSAGE_KEY, "How old?");
    assertThat(turn.error()).hasMessageThat().startsWith("Validation failed for interrupt age_1:");
    assertThat(turn.error()).hasMessageThat().doesNotContain("old");
  }

  @Test
  public void requestInput_responseSchema_outputsTheAnswerAsTheSchemaReadsIt() {
    FunctionNode<Content, Object> asker =
        FunctionNodes.of(
            "asker",
            Content.class,
            Object.class,
            (ctx, message) ->
                FunctionNodes.requestInput(
                    "age_1", "How old?", /* payload= */ null, WorkflowResumeTesting.AGE_SCHEMA));
    WorkflowSession session = new WorkflowSession(chain(asker, captureInput("reply")));
    session.advance(go());

    ImmutableList<Event> events =
        session.turn(requestAnswer("age_1", ImmutableMap.of("age", "25")));

    assertThat(replyInput(events)).isEqualTo(ImmutableMap.of("age", 25));
  }

  @Test
  public void requestInput_payloadWithNoJsonForm_failsTheAskingNode() {
    FunctionNode<Content, String> asker =
        FunctionNodes.of(
            "asker",
            Content.class,
            String.class,
            (ctx, message) -> FunctionNodes.requestInput("ok_1", "ok?", new Object()));

    WorkflowResumeTesting.FailedTurn turn = new WorkflowSession(chain(asker)).failingTurn(go());

    assertThat(turn.error())
        .hasMessageThat()
        .isEqualTo("payload of requestInput has no JSON form as java.lang.Object.");
    assertThat(
            turn.events().stream()
                .filter(event -> event.errorCode().isPresent())
                .map(WorkflowResumeTesting::pathOf))
        .containsExactly("wf@1/asker@1");
  }

  @Test
  public void requestInput_responseSchemaWithNoJsonForm_failsTheAskingNode() {
    Schema noJsonForm = Schema.builder().default_(new Object()).build();
    FunctionNode<Content, String> asker =
        FunctionNodes.of(
            "asker",
            Content.class,
            String.class,
            (ctx, message) ->
                FunctionNodes.requestInput("ok_1", "ok?", /* payload= */ null, noJsonForm));

    WorkflowResumeTesting.FailedTurn turn = new WorkflowSession(chain(asker)).failingTurn(go());

    assertThat(turn.error()).isInstanceOf(IllegalArgumentException.class);
    assertThat(
            turn.events().stream()
                .filter(event -> event.errorCode().isPresent())
                .map(WorkflowResumeTesting::pathOf))
        .containsExactly("wf@1/asker@1");
  }

  @Test
  @SuppressWarnings("CatchingUnchecked") // Bodies often catch Exception.
  public void runNode_childPauseCaughtAsException_stillPausesTheParent() {
    FunctionNode<Content, Object> parent =
        FunctionNodes.builder(Content.class, Object.class)
            .name("parent")
            .rerunOnResume(true)
            .body((ctx, message) -> {
              try {
                return ctx.runNode(
                        longRunningAsk("asker", "name_1"),
                        null,
                        RunNodeConfig.builder().runId("b").build())
                    .blockingGet();
              } catch (Exception e) {
                return "swallowed";
              }
            })
            .build();
    WorkflowSession session = new WorkflowSession(chain(parent, captureInput("reply")));
    ImmutableMap<String, Object> details = ImmutableMap.of("name", "John");

    ImmutableList<Event> paused = session.turn(go());
    ImmutableList<Event> events = session.turn(answer("name_1", details));

    assertThat(WorkflowResumeTesting.pathsOf(paused)).doesNotContain("wf@1/parent@1");
    assertThat(WorkflowResumeTesting.pathsOf(paused)).doesNotContain("wf@1/reply@1");
    assertThat(replyInput(events)).isEqualTo(details);
  }

  @Test
  public void builder_rerunOnResumeBodyAsking_readsTypedAnswerFromResumeInputs() {
    AtomicReference<Order> typedAnswer = new AtomicReference<>();
    FunctionNode<Content, Order> asker =
        FunctionNodes.builder(Content.class, Order.class)
            .name("asker")
            .rerunOnResume(true)
            .body(
                (ctx, message) -> {
                  if (!ctx.resumeInputs().containsKey("o_1")) {
                    return FunctionNodes.requestInput("o_1", "Which order?");
                  }
                  Order answer = FunctionNodes.resumeInput(ctx, "o_1", Order.class);
                  typedAnswer.set(answer);
                  return answer;
                })
            .build();
    WorkflowSession session = new WorkflowSession(chain(asker, captureInput("reply")));
    session.advance(go());

    ImmutableList<Event> events =
        session.turn(requestResult("o_1", ImmutableMap.of("id", "a1", "quantity", 3L)));

    assertThat(typedAnswer.get()).isEqualTo(new Order("a1", 3));
    assertThat(replyInput(events)).isEqualTo(ImmutableMap.of("id", "a1", "quantity", 3));
  }

  @Test
  public void resumeInput_class_readsAnswerAsTheRequestedType() {
    Context context =
        nodeContext(
            TestNode.of("asker"),
            ImmutableMap.of("order_1", ImmutableMap.of("id", "a1", "quantity", 3L)));

    Order answer = FunctionNodes.resumeInput(context, "order_1", Order.class);

    assertThat(answer).isEqualTo(new Order("a1", 3));
  }

  @Test
  public void resumeInput_typeReference_readsGenericAnswerAsTheRequestedType() {
    Context context =
        nodeContext(
            TestNode.of("asker"),
            ImmutableMap.of(
                "orders_1",
                ImmutableList.of(
                    ImmutableMap.of("id", "a1", "quantity", 3L),
                    ImmutableMap.of("id", "a2", "quantity", 5L))));

    List<Order> answer =
        FunctionNodes.resumeInput(context, "orders_1", new TypeReference<List<Order>>() {});

    assertThat(answer).containsExactly(new Order("a1", 3), new Order("a2", 5)).inOrder();
  }

  @Test
  public void resumeInput_missingAnswer_fails() {
    Context context = nodeContext(TestNode.of("asker"), ImmutableMap.of());

    IllegalStateException failure =
        assertThrows(
            IllegalStateException.class,
            () -> FunctionNodes.resumeInput(context, "order_1", Order.class));

    assertThat(failure)
        .hasMessageThat()
        .isEqualTo("The context has no resumed input with interrupt ID 'order_1'.");
  }

  @Test
  public void resumeInput_nullAnswerOnResume_readsNullWithoutAskingAgain() {
    FunctionNode<Content, String> asker =
        FunctionNodes.builder(Content.class, String.class)
            .name("asker")
            .rerunOnResume(true)
            .body((ctx, message) -> {
              if (!ctx.resumeInputs().containsKey("order_1")) {
                return FunctionNodes.requestInput("order_1", "Which order?");
              }
              Order answer = FunctionNodes.resumeInput(ctx, "order_1", Order.class);
              return answer == null ? "no order" : answer.id();
            })
            .build();
    WorkflowSession session = new WorkflowSession(chain(asker, captureInput("reply")));
    ImmutableList<Event> paused = session.turn(go());

    ImmutableList<Event> events =
        session.turn(requestAnswer("order_1", Collections.singletonMap("result", null)));

    assertThat(onlyRequest(paused).id()).hasValue("order_1");
    assertThat(WorkflowResumeTesting.requests(events)).isEmpty();
    assertThat(replyInput(events)).isEqualTo("no order");
  }

  @Test
  public void resumeInput_nullAnswerForPrimitive_fails() {
    Context context =
        nodeContext(TestNode.of("asker"), Collections.singletonMap("quantity_1", null));

    NodeInputValidationException failure =
        assertThrows(
            NodeInputValidationException.class,
            () -> FunctionNodes.resumeInput(context, "quantity_1", int.class));

    assertThat(failure)
        .hasMessageThat()
        .isEqualTo(
            "validation error: resumed input with interrupt ID 'quantity_1' does not accept null"
                + " (expected int).");
  }

  @Test
  public void resumeInput_wrongAnswerTypeOnResume_failsTheWorkflow() {
    FunctionNode<Content, Order> asker =
        FunctionNodes.builder(Content.class, Order.class)
            .name("asker")
            .rerunOnResume(true)
            .body((ctx, message) ->
                ctx.resumeInputs().containsKey("order_1")
                    ? FunctionNodes.resumeInput(ctx, "order_1", Order.class)
                    : FunctionNodes.requestInput("order_1", "Which order?"))
            .build();
    WorkflowSession session = new WorkflowSession(chain(asker, captureInput("reply")));
    ImmutableList<Event> paused = session.turn(go());

    WorkflowResumeTesting.FailedTurn turn =
        session.failingTurn(requestResult("order_1", "not an order"));

    assertThat(onlyRequest(paused).id()).hasValue("order_1");
    assertThat(turn.error()).isInstanceOf(NodeInputValidationException.class);
    assertThat(turn.error())
        .hasMessageThat()
        .isEqualTo(
            "validation error: resumed input with interrupt ID 'order_1' does not match "
                + FunctionNodeTest.Order.class.getName()
                + ".");
    assertThat(WorkflowResumeTesting.pathsOf(turn.events())).doesNotContain("wf@1/reply@1");
  }

  @Test
  public void of_requestInputAnsweredWithAMapOnARecordOutput_keepsKeysTheRecordLacks() {
    // As in ADK Kotlin, the answer is not read as an Order, so it keeps the key Order lacks.
    WorkflowSession session =
        new WorkflowSession(chain(asker(Order.class, "o_1"), captureInput("reply")));
    session.advance(go());
    ImmutableMap<String, Object> answer = ImmutableMap.of("id", "a1", "quantity", 3L, "gift", true);

    ImmutableList<Event> events = session.turn(requestResult("o_1", answer));

    assertThat(WorkflowResumeTesting.outputEventAt(events, "wf@1/asker@1").output())
        .hasValue(answer);
    assertThat(replyInput(events)).isEqualTo(answer);
  }

  @Test
  public void of_requestInputAnsweredWithAnotherType_outputsItAndTheSuccessorRejectsIt() {
    FunctionNode<Integer, Integer> twice =
        FunctionNodes.of("twice", Integer.class, Integer.class, (ctx, n) -> n * 2);
    WorkflowSession session = new WorkflowSession(chain(asker(Integer.class, "n_1"), twice));
    session.advance(go());

    WorkflowResumeTesting.FailedTurn turn = session.failingTurn(requestResult("n_1", "abc"));

    assertThat(WorkflowResumeTesting.outputEventAt(turn.events(), "wf@1/asker@1").output())
        .hasValue("abc");
    assertThat(turn.error())
        .hasMessageThat()
        .isEqualTo("validation error: input of node 'twice' does not match java.lang.Integer.");
  }

  @Test
  public void of_requestInputAnsweredOnAVoidOutput_outputsTheAnswer() {
    WorkflowSession session =
        new WorkflowSession(chain(asker(Void.class, "p_1"), captureInput("reply")));
    session.advance(go());

    ImmutableList<Event> events = session.turn(requestResult("p_1", "yes"));

    assertThat(replyInput(events)).isEqualTo("yes");
  }

  @Test
  public void of_typedPortsHandedAnEvent_failNamingTheEventType() {
    // Arrange
    Event event = Event.builder().author("someone").build();
    FunctionNode<String, String> text =
        FunctionNodes.of("text", String.class, String.class, (ctx, in) -> in);
    FunctionNode<Order, String> order =
        FunctionNodes.of("order", Order.class, String.class, (ctx, in) -> in.id());

    // Act
    RunResult intoText = run(chain(handing(event, text)));
    RunResult intoOrder = run(chain(handing(event, order)));

    // Assert
    assertThat(intoText.errorMessage("NodeInputValidationException"))
        .isEqualTo(
            "validation error: input of node 'text' expected java.lang.String, but got Event.");
    assertThat(intoOrder.errorMessage("NodeInputValidationException"))
        .isEqualTo(
            "validation error: input of node 'order' expected "
                + Order.class.getName()
                + ", but got Event.");
  }

  @Test
  public void of_recordPortFedAMessageOfJsonNull_failsWithAValidationError() {
    FunctionNode<Order, String> describe =
        FunctionNodes.of("describe", Order.class, String.class, (ctx, order) -> order.id());

    RunResult result = runOn(chain(describe), "null");

    assertThat(result.errorMessage("NodeInputValidationException"))
        .isEqualTo(
            "validation error: input of node 'describe' does not match "
                + Order.class.getName()
                + ".");
  }

  @Test
  public void of_portsFedTheUserMessage_readItByTheirType() {
    // Arrange: text types get the message's text, other typed ports its JSON, the rest the message.
    String json = "{\"id\": \"a1\", \"quantity\": 3}";
    FunctionNode<String, String> text =
        FunctionNodes.of("text", String.class, String.class, (ctx, in) -> in);
    FunctionNode<byte[], String> bytes =
        FunctionNodes.of("bytes", byte[].class, String.class, (ctx, in) -> new String(in, UTF_8));
    FunctionNode<Order, String> order =
        FunctionNodes.of(
            "order", Order.class, String.class, (ctx, in) -> in.id() + " x" + in.quantity());
    FunctionNode<Integer, Integer> increment =
        FunctionNodes.of("increment", int.class, Integer.class, (ctx, n) -> n + 1);
    FunctionNode<Content, String> content =
        FunctionNodes.of("content", Content.class, String.class, (ctx, in) -> in.text());
    FunctionNode<Object, String> any =
        FunctionNodes.of(
            "any",
            Object.class,
            String.class,
            (ctx, in) -> in instanceof Content message ? "message " + message.text() : "other");
    FunctionNode<Event, String> event =
        FunctionNodes.of("event", Event.class, String.class, (ctx, in) -> in.author());

    // Act
    Object textOutput = outputOn(text, json);
    // byte[] is a text type, which Jackson reads as base64.
    Object bytesOutput = outputOn(bytes, "aGk=");
    Object orderOutput = outputOn(order, json);
    // Read as JSON, the message is the string "41"; its raw text would fail the int port.
    Object incrementOutput = outputOn(increment, "\"41\"");
    Object contentOutput = outputOn(content, json);
    Object anyOutput = outputOn(any, json);
    Object eventOutput = outputOn(event, "{\"author\": \"someone\"}");

    // Assert
    assertThat(textOutput).isEqualTo(json);
    assertThat(bytesOutput).isEqualTo("hi");
    assertThat(orderOutput).isEqualTo("a1 x3");
    assertThat(incrementOutput).isEqualTo(42);
    assertThat(contentOutput).isEqualTo(json);
    assertThat(anyOutput).isEqualTo("message " + json);
    assertThat(eventOutput).isEqualTo("someone");
  }

  @Test
  public void of_stringPortFedAMultiPartMessage_readsItsTextPartsJoined() {
    // Arrange
    FunctionNode<String, String> echo =
        FunctionNodes.of("echo", String.class, String.class, (ctx, text) -> text);
    Content message =
        Content.fromParts(
            Part.fromText("Hello "),
            Part.fromBytes(new byte[] {1, 2}, "image/png"),
            Part.fromText("World"));

    // Act
    RunResult result = run(chain(echo), message);

    // Assert: the image part is dropped.
    result.assertCompleted();
    assertThat(result.outputAt("wf@1/echo@1")).isEqualTo("Hello World");
  }

  @Test
  public void of_typedPortsFedAnAnswerWithThoughts_readOnlyTheAnswer() {
    // Arrange
    FunctionNode<String, String> text =
        FunctionNodes.of("text", String.class, String.class, (ctx, in) -> in);
    FunctionNode<Order, String> order =
        FunctionNodes.of(
            "order", Order.class, String.class, (ctx, in) -> in.id() + " x" + in.quantity());

    // Act
    RunResult intoText = run(chain(emitter("produce", answerWithThoughts("hello")), text));
    RunResult intoOrder =
        run(
            chain(
                emitter("produce", answerWithThoughts("{\"id\": \"a1\", \"quantity\": 3}")),
                order));

    // Assert
    intoText.assertCompleted();
    intoOrder.assertCompleted();
    assertThat(intoText.outputAt("wf@1/text@1")).isEqualTo("hello");
    assertThat(intoOrder.outputAt("wf@1/order@1")).isEqualTo("a1 x3");
  }

  @Test
  public void of_listOfRecordsPortFedAJsonMessage_readsEachRecord() {
    // Arrange
    FunctionNode<List<Order>, List<Integer>> scale =
        FunctionNodes.of(
            "scale",
            new TypeReference<List<Order>>() {},
            new TypeReference<List<Integer>>() {},
            (ctx, orders) ->
                orders.stream().map(o -> o.quantity() * 10).collect(toImmutableList()));

    // Act
    Object output =
        outputOn(scale, "[{\"id\": \"a1\", \"quantity\": 1}, {\"id\": \"b2\", \"quantity\": 2}]");

    // Assert
    assertThat(output).isEqualTo(ImmutableList.of(10, 20));
  }

  @Test
  public void of_enumPortFedAMessageThatIsNotJson_readsItsText() {
    // Arrange
    FunctionNode<Status, Status> status =
        FunctionNodes.of("status", Status.class, Status.class, (ctx, in) -> in);

    // Act
    Object output = outputOn(status, "SHIPPED");

    // Assert
    assertThat(output).isEqualTo("SHIPPED");
  }

  @Test
  public void of_enumPortFedAQuotedName_readsTheName() {
    // Arrange
    FunctionNode<Status, Status> status =
        FunctionNodes.of("status", Status.class, Status.class, (ctx, in) -> in);
    FunctionNode<Color, Color> color =
        FunctionNodes.of("color", Color.class, Color.class, (ctx, in) -> in);

    // Act
    Object statusOutput = outputOn(status, "\"SHIPPED\"");
    Object colorOutput = outputOn(color, "\"dark-blue\"");

    // Assert: as in ADK Python, an enum port takes its name with or without JSON quotes.
    assertThat(statusOutput).isEqualTo("SHIPPED");
    assertThat(colorOutput).isEqualTo("dark-blue");
  }

  @Test
  public void of_enumPortFedAnUnknownOrPaddedName_failsWithAValidationError() {
    // Arrange
    FunctionNode<Status, Status> status =
        FunctionNodes.of("status", Status.class, Status.class, (ctx, in) -> in);
    String error =
        "validation error: input of node 'status' does not match " + Status.class.getName() + ".";

    // Act
    RunResult unknown = runOn(chain(status), "\"FOO\"");
    RunResult padded = runOn(chain(status), " SHIPPED");
    RunResult quotedPadded = runOn(chain(status), "\" SHIPPED\"");

    // Assert
    assertThat(unknown.errorMessage("NodeInputValidationException")).isEqualTo(error);
    assertThat(padded.errorMessage("NodeInputValidationException")).isEqualTo(error);
    assertThat(quotedPadded.errorMessage("NodeInputValidationException")).isEqualTo(error);
  }

  @Test
  public void of_stringPortFedAQuotedMessage_keepsTheQuotes() {
    // Arrange
    FunctionNode<String, String> echo =
        FunctionNodes.of("echo", String.class, String.class, (ctx, s) -> s);

    // Act
    Object output = outputOn(echo, "\"hi\"");

    // Assert
    assertThat(output).isEqualTo("\"hi\"");
  }

  @Test
  public void of_characterPortFedTheMessageNull_failsWithAValidationError() {
    // Arrange
    FunctionNode<Character, Character> echo =
        FunctionNodes.of("echo", Character.class, Character.class, (ctx, c) -> c);

    // Act
    RunResult result = runOn(chain(echo), "null");

    // Assert
    assertThat(result.errorMessage("NodeInputValidationException"))
        .isEqualTo("validation error: input of node 'echo' does not match java.lang.Character.");
  }

  @Test
  public void of_characterPortFedAMessage_readsItsText() {
    // Arrange
    FunctionNode<Character, Character> echo =
        FunctionNodes.of("echo", Character.class, Character.class, (ctx, c) -> c);

    // Act
    Object output = outputOn(echo, "7");

    // Assert: read as JSON, "7" would be the number 7, which Jackson takes as a code point.
    assertThat(output).isEqualTo("7");
  }

  @Test
  public void of_recordPortFedAMessageThatIsNotJson_failsWithoutQuotingIt() {
    FunctionNode<Order, String> describe =
        FunctionNodes.of("describe", Order.class, String.class, (ctx, order) -> order.id());

    RunResult result = runOn(chain(describe), "plain words");

    assertThat(result.errorMessage("NodeInputValidationException"))
        .isEqualTo(
            "validation error: input of node 'describe' does not match "
                + Order.class.getName()
                + ".");
  }

  @Test
  public void of_mapPortFedAMessage_readsAJsonIntegerAsAnInteger() {
    // Act
    Object output = outputOn(counting(), "{\"count\": 42}");

    // Assert
    assertThat(output).isEqualTo("Integer:42");
  }

  @Test
  public void of_mapPortFedAMessage_readsAnIntegerPastTheIntRangeAsALong() {
    // Act
    Object output = outputOn(counting(), "{\"count\": 3000000000}");

    // Assert
    assertThat(output).isEqualTo("Long:3000000000");
  }

  @Test
  public void of_mapPortFedAMessage_readsAnIntegerPastTheLongRangeExactly() {
    // Act
    Object output = outputOn(counting(), "{\"count\": 12345678901234567890}");

    // Assert: ADK Kotlin reads it as a Double, but Java ports can hold an exact BigInteger.
    assertThat(output).isEqualTo("BigInteger:12345678901234567890");
  }

  @Test
  public void of_mapPortFedAMessage_readsJsonIntegersInAListAsIntegers() {
    // Arrange
    FunctionNode<Map<String, Object>, String> counts =
        FunctionNodes.of(
            "counts",
            new TypeReference<Map<String, Object>>() {},
            String.class,
            (ctx, in) ->
                ((List<?>) in.get("counts"))
                    .stream()
                        .map(count -> count.getClass().getSimpleName() + ":" + count)
                        .collect(joining(",")));

    // Act
    Object output = outputOn(counts, "{\"counts\": [42, 7]}");

    // Assert
    assertThat(output).isEqualTo("Integer:42,Integer:7");
  }

  @Test
  public void of_bigIntegerPortFedAWholeNumberPastTheLongRange_readsItExactly() {
    // Act
    Object output = outputOn(describing(BigInteger.class), "12345678901234567890");

    // Assert
    assertThat(output).isEqualTo("BigInteger:12345678901234567890");
  }

  @Test
  public void of_bigDecimalPortFedAWholeNumberPastTheLongRange_readsItExactly() {
    // Act
    Object output = outputOn(describing(BigDecimal.class), "12345678901234567890");

    // Assert
    assertThat(output).isEqualTo("BigDecimal:12345678901234567890");
  }

  @Test
  public void of_mapPortFedAMessageWithAnInfiniteNumber_failsSinceItReadsTheText() {
    // Act: a number that is not finite makes the text not JSON, as in ADK Kotlin.
    RunResult inMap = runOn(chain(counting()), "{\"x\": 1e400}");
    RunResult inList = runOn(chain(counting()), "{\"x\": [1, 1e400]}");

    // Assert
    String expected =
        "validation error: input of node 'count' does not match"
            + " java.util.Map<java.lang.String,java.lang.Object>.";
    assertThat(inMap.errorMessage("NodeInputValidationException")).isEqualTo(expected);
    assertThat(inList.errorMessage("NodeInputValidationException")).isEqualTo(expected);
  }

  @Test
  public void of_portsFedScalars_readOnlyTheJsonTypeAQuotedLiteralOrAWholeNumber() {
    // Arrange
    record Reading(int count, double ratio, boolean flag) {}
    record Tally(List<Integer> counts, Map<String, Boolean> flags) {}
    record Blank(@JsonSetter(nulls = Nulls.AS_EMPTY) int n) {}
    record Keyed(Map<Integer, String> byId) {}
    record Optionals(OptionalInt n, OptionalLong l, OptionalDouble d) {}
    ImmutableList<Case> cases =
        ImmutableList.of(
            new Case("3", int.class, "Integer:3"),
            new Case(3.0, int.class, "Integer:3"),
            new Case("3.0", int.class, "Integer:3"),
            new Case("1e2", int.class, "Integer:100"),
            new Case(new BigDecimal("3.000"), int.class, "Integer:3"),
            new Case("003", int.class, "fails"),
            new Case("+3", int.class, "fails"),
            new Case(" 3", int.class, "fails"),
            new Case("1_000", int.class, "fails"),
            new Case(3.5, int.class, "fails"),
            new Case("1e999", int.class, "fails"),
            new Case(3_000_000_000L, int.class, "fails"),
            new Case(true, int.class, "fails"),
            // As in ADK Kotlin, a fraction reads as a double first.
            new Case("2.9999999999999999999", int.class, "Integer:3"),
            new Case("1e-400", int.class, "Integer:0"),
            new Case(new BigDecimal("3.0000000000000000001"), int.class, "Integer:3"),
            new Case("9007199254740993.0", long.class, "Long:9007199254740992"),
            // A long reads a BigInteger exactly, and nothing past its range.
            new Case(new BigInteger("9007199254740993"), long.class, "Long:9007199254740993"),
            new Case(new BigInteger("9223372036854775808"), long.class, "fails"),
            new Case((double) Long.MAX_VALUE, long.class, "fails"),
            new Case("300", short.class, "Short:300"),
            new Case(70000, short.class, "fails"),
            new Case(200, byte.class, "fails"),
            new Case("1.5", Double.class, "Double:1.5"),
            new Case("3", Double.class, "Double:3.0"),
            new Case(3, Double.class, "Double:3.0"),
            new Case("NaN", Double.class, "fails"),
            new Case("Infinity", Double.class, "fails"),
            new Case("1e999", Double.class, "fails"),
            new Case(true, Double.class, "fails"),
            new Case("1.5", float.class, "Float:1.5"),
            new Case(1e39, float.class, "fails"),
            new Case("true", boolean.class, "Boolean:true"),
            new Case("false", boolean.class, "Boolean:false"),
            new Case(1, boolean.class, "fails"),
            new Case("TRUE", boolean.class, "fails"),
            new Case("yes", boolean.class, "fails"),
            // A char reads one character of text, not a code point or the text null.
            new Case("A", char.class, "Character:A"),
            new Case(65, char.class, "fails"),
            new Case("AB", Character.class, "fails"),
            new Case("null", Character.class, "fails"),
            new Case(3, String.class, "fails"),
            // A BigInteger reads a whole number.
            new Case(3.0, BigInteger.class, "BigInteger:3"),
            // Records, lists and maps read each field, element and value the same way.
            new Case(
                ImmutableMap.of("count", "1e2", "ratio", "1.5", "flag", "true"),
                Reading.class,
                "Reading:Reading[count=100, ratio=1.5, flag=true]"),
            new Case(
                ImmutableMap.of("count", "003", "ratio", 1, "flag", true), Reading.class, "fails"),
            new Case(
                ImmutableMap.of("count", 3, "ratio", "NaN", "flag", true), Reading.class, "fails"),
            new Case(ImmutableMap.of("count", 3, "ratio", 1, "flag", 1), Reading.class, "fails"),
            new Case(
                JsonNodeFactory.instance.objectNode().putNull("n"),
                Blank.class,
                "Blank:Blank[n=0]"),
            new Case(
                ImmutableMap.of(
                    "counts",
                    ImmutableList.of("3", 3.0, "1e2"),
                    "flags",
                    ImmutableMap.of("a", "true")),
                Tally.class,
                "Tally:Tally[counts=[3, 3, 100], flags={a=true}]"),
            new Case(ImmutableMap.of("counts", ImmutableList.of("+3")), Tally.class, "fails"),
            new Case(ImmutableMap.of("flags", ImmutableMap.of("a", "yes")), Tally.class, "fails"),
            // Map keys, which JSON writes as text, read as values of their type do.
            new Case(
                ImmutableMap.of("byId", ImmutableMap.of("3.0", "a")),
                Keyed.class,
                "Keyed:Keyed[byId={3=a}]"),
            new Case(ImmutableMap.of("byId", ImmutableMap.of("003", "a")), Keyed.class, "fails"),
            // OptionalInt, OptionalLong and OptionalDouble read as int, long and double; null is
            // empty.
            new Case(
                ImmutableMap.of("n", 2.0, "l", 2.0),
                Optionals.class,
                "Optionals:Optionals[n=OptionalInt[2], l=OptionalLong[2], d=OptionalDouble.empty]"),
            new Case(
                ImmutableMap.of("n", "3", "l", "1e2", "d", "2.5"),
                Optionals.class,
                "Optionals:Optionals[n=OptionalInt[3], l=OptionalLong[100],"
                    + " d=OptionalDouble[2.5]]"),
            new Case(ImmutableMap.of("n", 3_000_000_000L), Optionals.class, "fails"),
            new Case(
                ImmutableMap.of("l", 3_000_000_000L),
                Optionals.class,
                "Optionals:Optionals[n=OptionalInt.empty, l=OptionalLong[3000000000],"
                    + " d=OptionalDouble.empty]"),
            new Case(ImmutableMap.of("n", "003"), Optionals.class, "fails"),
            new Case(ImmutableMap.of("l", "003"), Optionals.class, "fails"),
            new Case(ImmutableMap.of("d", "NaN"), Optionals.class, "fails"),
            new Case(
                JsonNodeFactory.instance.objectNode().putNull("n"),
                Optionals.class,
                "Optionals:Optionals[n=OptionalInt.empty, l=OptionalLong.empty,"
                    + " d=OptionalDouble.empty]"));

    // Act
    ImmutableMap<String, Object> actual = readAll(cases);

    // Assert
    assertThat(actual).containsExactlyEntriesIn(expected(cases)).inOrder();
  }

  @Test
  public void of_enumPortsFedNumbers_readOnlyTheNumbersJacksonWritesForThem() {
    // Arrange
    ImmutableList<Case> cases =
        ImmutableList.of(
            new Case("SHIPPED", Status.class, "Status:SHIPPED"),
            new Case(" SHIPPED", Status.class, "fails"),
            new Case("SHIPPED\u0001", Status.class, "fails"),
            new Case(0, Status.class, "fails"),
            new Case("1", Status.class, "fails"),
            // Level reads its JsonValue; Rank reads an int or long ordinal.
            new Case(2, Level.class, "Level:HIGH"),
            new Case(1L, Rank.class, "Rank:HIGH"),
            new Case(2, Rank.class, "fails"),
            new Case(-1, Rank.class, "fails"),
            new Case(1.0, Rank.class, "fails"),
            new Case(BigInteger.ZERO, Rank.class, "fails"),
            // Coded and Flipped read no number; Unwritable reads names only.
            new Case(0, Coded.class, "fails"),
            new Case(1, Coded.class, "fails"),
            new Case(2, Coded.class, "fails"),
            new Case(3, Coded.class, "fails"),
            new Case(ImmutableMap.of("rank", 0), Flipped.class, "fails"),
            new Case(0, Unwritable.class, "fails"),
            new Case("ONE", Unwritable.class, "Unwritable:ONE"));

    // Act
    ImmutableMap<String, Object> actual = readAll(cases);

    // Assert
    assertThat(actual).containsExactlyEntriesIn(expected(cases)).inOrder();
  }

  @Test
  public void of_genaiPortsFedScalars_readThemAsOtherPortsDo() {
    // Arrange
    FunctionNode<Part, String> thought =
        FunctionNodes.of(
            "thought", Part.class, String.class, (ctx, p) -> "thought " + p.thought().orElse(null));
    FunctionNode<Content, String> role =
        FunctionNodes.of(
            "role", Content.class, String.class, (ctx, c) -> "role " + c.role().orElse(null));

    // Act
    Object quoted = readWith(ImmutableMap.of("thought", "true"), thought);
    Object upperCase = readWith(ImmutableMap.of("thought", "TRUE"), thought);
    Object number = readWith(ImmutableMap.of("thought", 1), thought);
    Object numberAsText = readWith(ImmutableMap.of("role", 3), role);

    // Assert
    assertThat(quoted).isEqualTo("thought true");
    assertThat(upperCase).isEqualTo("fails");
    assertThat(number).isEqualTo("fails");
    assertThat(numberAsText).isEqualTo("fails");
  }

  @Test
  public void of_genaiPortsFedNullForAPrimitiveSetter_readTheDefault() {
    // Arrange: genai binds Part.Builder.thought(boolean), unlike a record port, where null fails.
    FunctionNode<Part, String> thought =
        FunctionNodes.of(
            "thought", Part.class, String.class, (ctx, p) -> "thought " + p.thought().orElse(null));
    FunctionNode<Content, String> role =
        FunctionNodes.of(
            "role", Content.class, String.class, (ctx, c) -> "role " + c.role().orElse(null));

    // Act
    Object nullThought =
        readWith(
            JsonNodeFactory.instance.objectNode().put("text", "hi").putNull("thought"), thought);
    Object nullThoughtInPart =
        readWith(
            ImmutableMap.of(
                "role",
                "user",
                "parts",
                ImmutableList.of(JsonNodeFactory.instance.objectNode().putNull("thought"))),
            role);

    // Assert
    assertThat(nullThought).isEqualTo("thought false");
    assertThat(nullThoughtInPart).isEqualTo("role user");
  }

  @Test
  public void of_primitiveArrayPortsFedScalars_readEachElementAsItsTypeDoes() {
    // Arrange
    FunctionNode<int[], String> ints =
        FunctionNodes.of("ints", int[].class, String.class, (ctx, in) -> Arrays.toString(in));
    FunctionNode<boolean[], String> flags =
        FunctionNodes.of("flags", boolean[].class, String.class, (ctx, in) -> Arrays.toString(in));
    FunctionNode<Counts, String> counts =
        FunctionNodes.of(
            "counts", Counts.class, String.class, (ctx, in) -> Arrays.toString(in.values));

    // Act
    Object literals = readWith(ImmutableList.of("3", 3.0, "1e2"), ints);
    Object paddedNumber = readWith(ImmutableList.of("003"), ints);
    Object nullElement = readWith(Arrays.asList(1, null), ints);
    Object booleans = readWith(ImmutableList.of("true", false), flags);
    Object numberAsBoolean = readWith(ImmutableList.of(1), flags);
    Object fieldElement = readWith(ImmutableMap.of("values", ImmutableList.of(" 4")), counts);
    Object nullField = readWith(JsonNodeFactory.instance.objectNode().putNull("values"), counts);
    Object skippedElement = readWith(ImmutableMap.of("values", Arrays.asList(1, null, 2)), counts);
    Object singleValue = readWith(ImmutableMap.of("values", 5), counts);

    // Assert
    assertThat(literals).isEqualTo("[3, 3, 100]");
    assertThat(paddedNumber).isEqualTo("fails");
    assertThat(nullElement).isEqualTo("fails");
    assertThat(booleans).isEqualTo("[true, false]");
    assertThat(numberAsBoolean).isEqualTo("fails");
    assertThat(fieldElement).isEqualTo("fails");
    assertThat(nullField).isEqualTo("[]");
    assertThat(skippedElement).isEqualTo("[1, 2]");
    assertThat(singleValue).isEqualTo("[5]");
  }

  @Test
  public void of_eventOrGenaiPortsFedAnUnknownKey_rejectIt() {
    // Arrange: each value has an unknown key, at its top level or deeper.
    ImmutableMap<String, Object> part = ImmutableMap.of("text", "hi", "extra", 1);
    ImmutableList<Case> cases =
        ImmutableList.of(
            new Case(ImmutableMap.of("author", "a", "extra", 1), Event.class, "fails"),
            new Case(
                ImmutableMap.of("actions", ImmutableMap.of("stateDetla", 1)), Event.class, "fails"),
            new Case(
                ImmutableMap.of("nodeInfo", ImmutableMap.of("pathh", "wf@1")),
                Event.class,
                "fails"),
            new Case(part, Part.class, "fails"),
            new Case(ImmutableList.of(part), Part[].class, "fails"),
            new Case(ImmutableMap.of("parts", ImmutableList.of(part)), Content.class, "fails"));

    // Act
    ImmutableMap<String, Object> actual = readAll(cases);

    // Assert
    assertThat(actual).containsExactlyEntriesIn(expected(cases)).inOrder();
  }

  @Test
  public void of_userRecordPortsFedAnUnknownKey_dropIt() {
    // Arrange: each value has unknown keys, also inside an event or genai value it holds.
    ImmutableMap<String, Object> event =
        ImmutableMap.of("author", "a", "extra", 1, "actions", ImmutableMap.of("stateDetla", 1));
    ImmutableMap<String, Object> part = ImmutableMap.of("text", "hi", "extra", 1);
    ImmutableMap<String, Object> content =
        ImmutableMap.of("parts", ImmutableList.of(part), "extra", 1);
    FunctionNode<Order, String> order =
        FunctionNodes.of("n", Order.class, String.class, (ctx, o) -> o.id() + " x" + o.quantity());
    FunctionNode<Envelope, String> envelope =
        FunctionNodes.of(
            "n", Envelope.class, String.class, (ctx, e) -> e.id() + " " + e.event().author());
    FunctionNode<Reply, String> reply =
        FunctionNodes.of(
            "n", Reply.class, String.class, (ctx, r) -> r.id() + " " + r.content().text());

    // Act
    Object orderOutput = readWith(ImmutableMap.of("id", "a1", "quantity", 3, "extra", 1), order);
    Object envelopeOutput =
        readWith(ImmutableMap.of("id", "e1", "event", event, "extra", 1), envelope);
    Object replyOutput = readWith(ImmutableMap.of("id", "r1", "content", content), reply);

    // Assert
    assertThat(orderOutput).isEqualTo("a1 x3");
    assertThat(envelopeOutput).isEqualTo("e1 a");
    assertThat(replyOutput).isEqualTo("r1 hi");
  }

  @Test
  public void of_eventListsAndGenaiMapPortsFedAnUnknownKey_rejectIt() {
    // Arrange
    FunctionNode<List<Event>, String> events =
        FunctionNodes.of(
            "n", new TypeReference<List<Event>>() {}, String.class, (ctx, l) -> l.get(0).author());
    FunctionNode<List<List<Event>>, String> nestedEvents =
        FunctionNodes.of(
            "n",
            new TypeReference<List<List<Event>>>() {},
            String.class,
            (ctx, l) -> l.get(0).get(0).author());
    FunctionNode<Map<String, Part>, String> parts =
        FunctionNodes.of(
            "n",
            new TypeReference<Map<String, Part>>() {},
            String.class,
            (ctx, m) -> m.get("a").text().orElse(""));

    // Act
    Object known = readWith(ImmutableList.of(ImmutableMap.of("author", "a")), events);
    Object eventsOutput =
        readWith(ImmutableList.of(ImmutableMap.of("author", "a", "extra", 1)), events);
    Object nestedKnown =
        readWith(ImmutableList.of(ImmutableList.of(ImmutableMap.of("author", "a"))), nestedEvents);
    Object nestedOutput =
        readWith(
            ImmutableList.of(ImmutableList.of(ImmutableMap.of("author", "a", "extra", 1))),
            nestedEvents);
    Object partsOutput =
        readWith(ImmutableMap.of("a", ImmutableMap.of("text", "hi", "extra", 1)), parts);

    // Assert
    assertThat(known).isEqualTo("a");
    assertThat(eventsOutput).isEqualTo("fails");
    assertThat(nestedKnown).isEqualTo("a");
    assertThat(nestedOutput).isEqualTo("fails");
    assertThat(partsOutput).isEqualTo("fails");
  }

  @Test
  public void of_recordWithUntypedFields_keepsTheNumberTypesItIsFed() {
    // Arrange
    record Loose(Object value, Map<String, Object> extra) {}
    BigInteger big = new BigInteger("123456789012345678901234567890");
    FunctionNode<Loose, String> describe =
        FunctionNodes.of(
            "n",
            Loose.class,
            String.class,
            (ctx, l) -> l.value().getClass().getSimpleName() + " " + l.extra().get("big"));

    // Act
    Object output =
        readWith(ImmutableMap.of("value", 3, "extra", ImmutableMap.of("big", big)), describe);

    // Assert
    assertThat(output).isEqualTo("Integer " + big);
  }

  @Test
  public void of_jacksonAnnotatedValues_roundTripToASuccessorTypedTheSame() {
    // Arrange: each value and the JSON form its typed node writes.
    record Written(Object value, Object json) {
      String key() {
        return value.getClass().getSimpleName() + ":" + value;
      }
    }
    ImmutableList<Written> roundTrips =
        ImmutableList.of(
            // Jackson writes a number: under a numeric shape, or ARRAY on an enum.
            new Written(Rank.HIGH, 1),
            new Written(
                new Voucher(Rank.HIGH, Status.SHIPPED, true, false),
                ImmutableMap.of("rank", 1, "status", 1, "open", 1, "paid", 0)),
            new Written(
                new Listed(Status.SHIPPED, true), ImmutableMap.of("status", 1, "lit", true)),
            // Jackson writes the @JsonValue, so LOW's 1, which is HIGH's ordinal, reads as LOW.
            new Written(Level.LOW, 1),
            new Written(Answer.NO, "n"),
            new Written(Padded.A, " a"),
            // Jackson writes text: STRING on scalars, and a char even under NUMBER.
            new Written(
                new Quoted(3, 9007199254740993L, 1.5, true),
                ImmutableMap.of(
                    "count", "3", "id", "9007199254740993", "price", "1.5", "paid", "true")),
            new Written(new Initials('A', 'B'), ImmutableMap.of("first", "A", "last", "B")));

    // Act
    ImmutableMap<String, Object> actual =
        roundTrips.stream().collect(toImmutableMap(Written::key, row -> roundTrip(row.value())));

    // Assert
    assertThat(actual)
        .containsExactlyEntriesIn(
            roundTrips.stream()
                .collect(
                    toImmutableMap(Written::key, row -> ImmutableList.of(row.json(), row.key()))))
        .inOrder();
  }

  @Test
  public void of_eventPortFedAMap_readsTheEvent() {
    FunctionNode<Event, String> read =
        FunctionNodes.of("read", Event.class, String.class, (ctx, event) -> event.author());

    RunResult result = run(chain(emitter("make", ImmutableMap.of("author", "someone")), read));

    result.assertCompleted();
    assertThat(result.outputAt("wf@1/read@1")).isEqualTo("someone");
  }

  @Test
  public void of_arrayPortFedItsOwnArray_getsTheSameArray() {
    String[] words = {"a", "b"};
    AtomicReference<String[]> received = new AtomicReference<>();
    FunctionNode<String[], Void> read =
        FunctionNodes.of(
            "read",
            String[].class,
            Void.class,
            (ctx, input) -> {
              received.set(input);
              return null;
            });

    RunResult result = run(chain(emitter("make", words), read));

    result.assertCompleted();
    assertThat(received.get()).isSameInstanceAs(words);
  }

  @Test
  public void of_intArrayPortFedAnIntArray_getsTheSameArray() {
    int[] numbers = {1, 2};
    AtomicReference<int[]> received = new AtomicReference<>();
    FunctionNode<int[], Void> read =
        FunctionNodes.of(
            "read",
            int[].class,
            Void.class,
            (ctx, input) -> {
              received.set(input);
              return null;
            });

    RunResult result = run(chain(emitter("make", numbers), read));

    result.assertCompleted();
    assertThat(received.get()).isSameInstanceAs(numbers);
  }

  @Test
  public void of_listOfContentPort_readsTheContentsLiveAndFromTheStoredJsonForm() {
    TypeReference<List<Content>> contents = new TypeReference<>() {};
    FunctionNode<Content, List<Content>> makeContents =
        FunctionNodes.of(
            "make_contents",
            Content.class,
            contents,
            (ctx, m) -> ImmutableList.of(Content.fromParts(Part.fromText("a")), m));
    FunctionNode<List<Content>, String> read =
        FunctionNodes.of(
            "read", contents, String.class, (ctx, list) -> list.get(0).text() + list.get(1).text());
    RunResult live = run(chain(makeContents, read));
    Node replay = emitter("make_contents", live.storedOutputAt("wf@1/make_contents@1"));

    RunResult fromStored = run(chain(replay, read));

    live.assertCompleted();
    fromStored.assertCompleted();
    assertThat(live.outputAt("wf@1/read@1")).isEqualTo("ago");
    assertThat(fromStored.outputAt("wf@1/read@1")).isEqualTo("ago");
  }

  @Test
  public void of_mapOfContentPort_readsTheContentsLiveAndFromTheStoredJsonForm() {
    TypeReference<Map<String, Content>> contents = new TypeReference<>() {};
    FunctionNode<Content, Map<String, Content>> makeContents =
        FunctionNodes.of(
            "make_contents", Content.class, contents, (ctx, m) -> ImmutableMap.of("first", m));
    FunctionNode<Map<String, Content>, String> read =
        FunctionNodes.of("read", contents, String.class, (ctx, map) -> map.get("first").text());
    RunResult live = run(chain(makeContents, read));
    Node replay = emitter("make_contents", live.storedOutputAt("wf@1/make_contents@1"));

    RunResult fromStored = run(chain(replay, read));

    live.assertCompleted();
    fromStored.assertCompleted();
    assertThat(live.outputAt("wf@1/read@1")).isEqualTo("go");
    assertThat(fromStored.outputAt("wf@1/read@1")).isEqualTo("go");
  }

  @Test
  public void of_listOfEventPort_readsTheEventsLiveAndFromTheStoredJsonForm() {
    TypeReference<List<Event>> events = new TypeReference<>() {};
    FunctionNode<Content, List<Event>> makeEvents =
        FunctionNodes.of(
            "make_events",
            Content.class,
            events,
            (ctx, m) -> ImmutableList.of(Event.builder().author("someone").content(m).build()));
    FunctionNode<List<Event>, String> read =
        FunctionNodes.of(
            "read",
            events,
            String.class,
            (ctx, list) -> list.get(0).author() + ":" + list.get(0).content().get().text());
    RunResult live = run(chain(makeEvents, read));
    Node replay = emitter("make_events", live.storedOutputAt("wf@1/make_events@1"));

    RunResult fromStored = run(chain(replay, read));

    live.assertCompleted();
    fromStored.assertCompleted();
    assertThat(live.outputAt("wf@1/read@1")).isEqualTo("someone:go");
    assertThat(fromStored.outputAt("wf@1/read@1")).isEqualTo("someone:go");
  }

  @Test
  public void of_jsonNodeInputPort_failsAtBuild() {
    // Act: Jackson reads the abstract JsonNode with a deserializer of its own, not a creator.
    WorkflowConfigurationException error =
        assertThrows(
            WorkflowConfigurationException.class,
            () -> FunctionNodes.of("n", JsonNode.class, String.class, (ctx, in) -> ""));

    // Assert
    assertThat(error)
        .hasMessageThat()
        .isEqualTo(
            "The input of node 'n' has type com.fasterxml.jackson.databind.JsonNode, which is an"
                + " interface or abstract class without a Jackson creator. Declare the port as a"
                + " concrete record, wrap the hierarchy in one, or use Object.class.");
  }

  @Test
  public void of_zoneIdOutputPort_failsAtBuild() {
    // Act
    WorkflowConfigurationException error =
        assertThrows(
            WorkflowConfigurationException.class,
            () -> FunctionNodes.of("n", String.class, ZoneId.class, (ctx, in) -> null));

    // Assert
    assertThat(error).hasMessageThat().startsWith("The output of node 'n'");
    assertThat(error)
        .hasMessageThat()
        .contains("ZoneId, which is an interface or abstract class without a Jackson creator");
  }

  @Test
  public void of_listOfZoneIdsPort_failsAtBuildNamingTheElement() {
    // Arrange
    TypeReference<List<ZoneId>> port = new TypeReference<>() {};

    // Act
    WorkflowConfigurationException error =
        assertThrows(
            WorkflowConfigurationException.class,
            () -> FunctionNodes.of("n", port, String.class, (ctx, in) -> ""));

    // Assert
    assertThat(error).hasMessageThat().startsWith("An element of the input of node 'n'");
    assertThat(error)
        .hasMessageThat()
        .contains("ZoneId, which is an interface or abstract class without a Jackson creator");
  }

  @Test
  public void of_genaiPortThatGenaiCannotCreate_failsAtBuild() {
    // Act: genai's own mapper, which reads a genai port, has no creator for Operation.
    WorkflowConfigurationException error =
        assertThrows(
            WorkflowConfigurationException.class,
            () -> FunctionNodes.of("n", Operation.class, String.class, (ctx, in) -> ""));

    // Assert
    assertThat(error)
        .hasMessageThat()
        .contains("Operation, which is an interface or abstract class without a Jackson creator");
  }

  @Test
  public void of_genaiBaseClassOutputPort_failsAtBuild() {
    // Act
    WorkflowConfigurationException error =
        assertThrows(
            WorkflowConfigurationException.class,
            () -> FunctionNodes.of("n", String.class, JsonSerializable.class, (ctx, in) -> null));

    // Assert
    assertThat(error)
        .hasMessageThat()
        .contains(
            "JsonSerializable, which is an interface or abstract class without a Jackson creator");
  }

  @Test
  public void builder_mapInputWithAToStringKey_failsAtBuild() {
    TypeReference<Map<UserId, String>> port = new TypeReference<>() {};

    WorkflowConfigurationException error =
        assertThrows(
            WorkflowConfigurationException.class, () -> FunctionNodes.builder(port, String.class));

    assertThat(error).hasMessageThat().contains("writes as a map key with toString()");
  }

  @Test
  public void builder_mapOutputWithAToStringKey_failsAtBuild() {
    TypeReference<Map<UserId, String>> port = new TypeReference<>() {};

    WorkflowConfigurationException error =
        assertThrows(
            WorkflowConfigurationException.class, () -> FunctionNodes.builder(String.class, port));

    assertThat(error).hasMessageThat().contains("writes as a map key with toString()");
  }

  @Test
  public void builder_mapInputWithAStringCreatorKey_failsAtBuild() {
    // Token writes no object, but its toString() key would come back as a different Token.
    TypeReference<Map<Token, String>> port = new TypeReference<>() {};

    WorkflowConfigurationException error =
        assertThrows(
            WorkflowConfigurationException.class, () -> FunctionNodes.builder(port, String.class));

    assertThat(error).hasMessageThat().contains("FunctionNodeTest$Token");
    assertThat(error).hasMessageThat().contains("writes as a map key with toString()");
  }

  @Test
  public void builder_mapOutputWithAStringCreatorKey_failsAtBuild() {
    TypeReference<Map<Token, String>> port = new TypeReference<>() {};

    WorkflowConfigurationException error =
        assertThrows(
            WorkflowConfigurationException.class, () -> FunctionNodes.builder(String.class, port));

    assertThat(error).hasMessageThat().contains("FunctionNodeTest$Token");
    assertThat(error).hasMessageThat().contains("writes as a map key with toString()");
  }

  @Test
  public void builder_mapPortsWithKeysJacksonParses_build() {
    TypeReference<Map<BigDecimal, String>> byAmount = new TypeReference<>() {};
    TypeReference<Map<ZoneId, String>> byZone = new TypeReference<>() {};

    assertThat(FunctionNodes.builder(byAmount, byZone)).isNotNull();
    assertThat(FunctionNodes.builder(byZone, byAmount)).isNotNull();
  }

  @Test
  public void of_mapPortsWithANumberKey_readTheKeyBack() {
    TypeReference<Map<Integer, String>> byId = new TypeReference<>() {};
    FunctionNode<Content, Map<Integer, String>> makeMap =
        FunctionNodes.of("make_map", Content.class, byId, (ctx, m) -> ImmutableMap.of(7, "x"));
    FunctionNode<Map<Integer, String>, Integer> read =
        FunctionNodes.of(
            "read", byId, Integer.class, (ctx, map) -> map.keySet().iterator().next() + 1);

    RunResult result = run(chain(makeMap, read));

    result.assertCompleted();
    assertThat(result.outputAt("wf@1/read@1")).isEqualTo(8);
  }

  @Test
  public void of_mapPortsWithAJsonValueKey_readTheKeyBack() {
    TypeReference<Map<Tag, String>> tags = new TypeReference<>() {};
    FunctionNode<Content, Map<Tag, String>> makeTags =
        FunctionNodes.of(
            "make_tags", Content.class, tags, (ctx, m) -> ImmutableMap.of(new Tag("t1"), "x"));
    FunctionNode<Map<Tag, String>, String> read =
        FunctionNodes.of(
            "read", tags, String.class, (ctx, map) -> map.keySet().iterator().next().name());

    RunResult result = run(chain(makeTags, read));

    result.assertCompleted();
    assertThat(result.outputAt("wf@1/read@1")).isEqualTo("t1");
  }

  @Test
  public void builder_requireConfirmation_asksBeforeTheBody() {
    AtomicInteger runs = new AtomicInteger();
    FunctionNode<Content, String> transfer = transfer(runs).requireConfirmation(true).build();

    ImmutableList<Event> events = new WorkflowSession(chain(transfer)).turn(go());

    FunctionCall request = confirmationRequest(events);
    assertThat(request.id()).hasValue(TRANSFER_CONFIRMATION);
    Map<String, Object> args = request.args().orElseThrow();
    assertThat(args)
        .containsEntry(
            RequestInput.MESSAGE_KEY, "Please approve or reject the tool call transfer().");
    assertThat((Map<?, ?>) args.get(RequestInput.PAYLOAD_KEY))
        .containsEntry("tool_name", "transfer");
    assertThat(runs.get()).isEqualTo(0);
  }

  @Test
  public void builder_requireConfirmation_approvedRunsTheBodyWithTheAnswer() {
    AtomicReference<@Nullable ToolConfirmation> seen = new AtomicReference<>();
    FunctionNode<Content, String> transfer =
        FunctionNodes.builder(Content.class, String.class)
            .name("transfer")
            .requireConfirmation(true)
            .body((ctx, message) -> {
              seen.set(ctx.toolConfirmation().orElse(null));
              return "sent";
            })
            .build();
    WorkflowSession session = new WorkflowSession(chain(transfer, captureInput("reply")));
    session.advance(go());
    Map<String, @Nullable Object> answer = new HashMap<>();
    answer.put("confirmed", true);
    answer.put("hint", null);
    answer.put("payload", ImmutableMap.of("limit", 50));

    ImmutableList<Event> events = session.turn(requestAnswer(TRANSFER_CONFIRMATION, answer));

    assertThat(replyInput(events)).isEqualTo("sent");
    assertThat(seen.get().confirmed()).isTrue();
    assertThat(seen.get().hint()).isEmpty();
    assertThat(seen.get().payload()).isEqualTo(ImmutableMap.of("limit", 50));
  }

  @Test
  public void builder_requireConfirmation_rejectedSkipsTheBodyAndOutputsTheRejection() {
    AtomicInteger runs = new AtomicInteger();
    FunctionNode<Content, String> transfer = transfer(runs).requireConfirmation(true).build();
    WorkflowSession session = new WorkflowSession(chain(transfer, captureInput("reply")));
    session.advance(go());

    ImmutableList<Event> events = session.turn(confirmation(TRANSFER_CONFIRMATION, false));

    assertThat(replyInput(events)).isEqualTo(REJECTED);
    assertThat(runs.get()).isEqualTo(0);
  }

  @Test
  public void resume_confirmationApprovedWithoutResumability_runsTheBodyOnceAndContinues() {
    AtomicInteger runs = new AtomicInteger();
    FunctionNode<Content, String> transfer = transfer(runs).requireConfirmation(true).build();
    WorkflowSession session =
        new WorkflowSession(chain(transfer, captureInput("reply")), /* resumable= */ false);
    ImmutableList<Event> askEvents = session.turn(go());

    ImmutableList<Event> events = session.turn(confirmation(TRANSFER_CONFIRMATION, true));

    assertThat(confirmationRequest(askEvents).id()).hasValue(TRANSFER_CONFIRMATION);
    assertThat(replyInput(events)).isEqualTo("sent");
    assertThat(runs.get()).isEqualTo(1);
  }

  @Test
  public void resume_confirmationRejectedWithoutResumability_outputsTheRejectionWithoutTheBody() {
    AtomicInteger runs = new AtomicInteger();
    FunctionNode<Content, String> transfer = transfer(runs).requireConfirmation(true).build();
    WorkflowSession session =
        new WorkflowSession(chain(transfer, captureInput("reply")), /* resumable= */ false);
    ImmutableList<Event> askEvents = session.turn(go());

    ImmutableList<Event> events = session.turn(confirmation(TRANSFER_CONFIRMATION, false));

    assertThat(confirmationRequest(askEvents).id()).hasValue(TRANSFER_CONFIRMATION);
    assertThat(replyInput(events)).isEqualTo(REJECTED);
    assertThat(runs.get()).isEqualTo(0);
  }

  @Test
  public void resume_laterAskAfterARejection_replaysTheRejection() {
    AtomicInteger runs = new AtomicInteger();
    FunctionNode<Content, String> transfer = transfer(runs).requireConfirmation(true).build();
    WorkflowSession session = new WorkflowSession(chain(transfer, new AskOnce("ask", "ask_1")));
    session.advance(go());
    session.advance(confirmation(TRANSFER_CONFIRMATION, false));

    ImmutableList<Event> events = session.turn(requestAnswer("ask_1", ImmutableMap.of("ok", true)));

    assertThat(WorkflowResumeTesting.outputEventAt(events, "wf@1/ask@1").output())
        .hasValue(ImmutableMap.of("received", REJECTED));
    assertThat(confirmationRequests(events)).isEmpty();
    assertThat(runs.get()).isEqualTo(0);
  }

  @Test
  public void resume_laterAskAfterAnApprovedRunWithoutOutput_doesNotRunTheBodyAgain() {
    AtomicInteger runs = new AtomicInteger();
    FunctionNode<Content, Void> notify =
        FunctionNodes.builder(Content.class, Void.class)
            .name("notify")
            .requireConfirmation(true)
            .body((ctx, message) -> {
              runs.incrementAndGet();
              return null;
            })
            .build();
    Node ask = new AskOnce("ask", "ask_1");
    WorkflowSession session =
        new WorkflowSession(
            Workflow.builder()
                .name("wf")
                .edges(new Edge(Start.INSTANCE, notify), new Edge(Start.INSTANCE, ask))
                .build());
    session.advance(go());
    session.advance(confirmation("wf_tool_confirmation:wf@1/notify@1", true));

    ImmutableList<Event> events = session.turn(requestAnswer("ask_1", ImmutableMap.of("ok", true)));

    assertThat(confirmationRequests(events)).isEmpty();
    assertThat(runs.get()).isEqualTo(1);
  }

  @Test
  public void resume_approvedBodyThatWaits_rerunsOnTheAnswerWithoutAskingAgain() {
    AtomicInteger runs = new AtomicInteger();
    FunctionNode<Content, Object> transfer =
        FunctionNodes.builder(Content.class, Object.class)
            .name("transfer")
            .requireConfirmation(true)
            .body((ctx, message) -> {
              runs.incrementAndGet();
              Object reply = ctx.resumeInputs().get("ask_1");
              return reply != null ? reply : WorkflowResumeTesting.interrupt("ask_1");
            })
            .build();
    WorkflowSession session = new WorkflowSession(chain(transfer, captureInput("reply")));
    List<Event> events = new ArrayList<>(session.turn(go()));
    events.addAll(session.turn(confirmation(TRANSFER_CONFIRMATION, true)));

    events.addAll(session.turn(answer("ask_1", ImmutableMap.of("ok", true))));

    assertThat(confirmationRequests(events)).hasSize(1);
    assertThat(replyInput(events)).isEqualTo(ImmutableMap.of("ok", true));
    assertThat(runs.get()).isEqualTo(2);
  }

  @Test
  public void resume_approvedBodyThatReturnsAnEventWithAnOutput_sendsTheOutput() {
    FunctionNode<Content, Event> transfer =
        FunctionNodes.builder(Content.class, Event.class)
            .name("transfer")
            .requireConfirmation(true)
            .body((ctx, message) -> Event.builder().output("sent").build())
            .build();
    WorkflowSession session = new WorkflowSession(chain(transfer, captureInput("reply")));
    session.advance(go());

    ImmutableList<Event> events = session.turn(confirmation(TRANSFER_CONFIRMATION, true));

    assertThat(replyInput(events)).isEqualTo("sent");
  }

  @Test
  public void resume_approvedBodyThatDelegatesItsOutput_writesNoEmptyEventAndIsNotRerun() {
    AtomicInteger runs = new AtomicInteger();
    FunctionNode<Void, String> child =
        FunctionNodes.of("child", Void.class, String.class, (ctx, unused) -> "child_done");
    FunctionNode<Content, String> parent =
        FunctionNodes.builder(Content.class, String.class)
            .name("parent")
            .requireConfirmation(true)
            .body((ctx, message) -> {
              runs.incrementAndGet();
              Object unused =
                  ctx.runNode(child, null, RunNodeConfig.builder().useAsOutput(true).build())
                      .blockingGet();
              return null;
            })
            .build();
    WorkflowSession session = new WorkflowSession(chain(parent, new AskOnce("review", "review")));
    session.advance(go());
    ImmutableList<Event> confirmed = session.turn(confirmation(PARENT_CONFIRMATION, true));

    session.advance(requestAnswer("review", ImmutableMap.of("ok", true)));

    ImmutableList<Event> parentEvents =
        confirmed.stream()
            .filter(event -> WorkflowResumeTesting.pathOf(event).startsWith("wf@1/parent@1"))
            .collect(toImmutableList());
    assertThat(WorkflowResumeTesting.pathsOf(parentEvents))
        .containsExactly("wf@1/parent@1/child@1");
    assertThat(parentEvents.get(0).output()).hasValue("child_done");
    assertThat(runs.get()).isEqualTo(1);
  }

  @Test
  public void resume_approvedBodyWhoseOnlyOutputIsDropped_isNotRerunWhenALaterNodeResumes() {
    AtomicInteger runs = new AtomicInteger();
    AtomicInteger childRuns = new AtomicInteger();
    FunctionNode<Void, String> child =
        FunctionNodes.of(
            "child",
            Void.class,
            String.class,
            (ctx, unused) -> {
              childRuns.incrementAndGet();
              return null;
            });
    FunctionNode<Content, String> parent =
        FunctionNodes.builder(Content.class, String.class)
            .name("parent")
            .requireConfirmation(true)
            .body((ctx, message) -> {
              runs.incrementAndGet();
              Object unused =
                  ctx.runNode(child, null, RunNodeConfig.builder().useAsOutput(true).build())
                      .blockingGet();
              return "fallback";
            })
            .build();
    WorkflowSession session = new WorkflowSession(chain(parent, new AskOnce("review", "review")));
    session.advance(go());
    session.advance(confirmation(PARENT_CONFIRMATION, true));

    session.advance(requestAnswer("review", ImmutableMap.of("ok", true)));

    assertThat(runs.get()).isEqualTo(1);
    assertThat(childRuns.get()).isEqualTo(1);
  }

  @Test
  public void resume_approvedBodyThatRoutesAfterAnEmptyDelegation_reachesTheRoutedNode() {
    FunctionNode<Content, Event> parent =
        delegatingToASilentChild(
            new AtomicInteger(),
            Event.builder()
                .actions(
                    EventActions.builder()
                        .route(ImmutableList.of(new Route.Tag("approved")))
                        .build())
                .build());
    Node reply = captureInput("reply");
    WorkflowSession session =
        new WorkflowSession(
            Workflow.builder()
                .name("wf")
                .edges(
                    new Edge(Start.INSTANCE, parent),
                    new Edge(parent, reply, new Route.Tag("approved")))
                .build());
    session.advance(go());

    ImmutableList<Event> events = session.turn(confirmation(PARENT_CONFIRMATION, true));

    assertThat(WorkflowResumeTesting.pathsOf(events)).contains("wf@1/reply@1");
  }

  @Test
  public void resume_approvedBodyThatSendsAMessageAfterAnEmptyDelegation_sendsItAndItsState() {
    FunctionNode<Content, Event> parent =
        delegatingToASilentChild(
            new AtomicInteger(),
            Event.builder()
                .content(Content.fromParts(Part.fromText("approved")))
                .output("dropped")
                .actions(
                    EventActions.builder()
                        .stateDelta(new HashMap<>(ImmutableMap.of("my_key", "my_value")))
                        .build())
                .build());
    FunctionNode<Object, String> read =
        FunctionNodes.of(
            "read", Object.class, String.class, (ctx, unused) -> "" + ctx.state().get("my_key"));
    WorkflowSession session = new WorkflowSession(chain(parent, read));
    session.advance(go());

    ImmutableList<Event> events = session.turn(confirmation(PARENT_CONFIRMATION, true));

    Event sent =
        events.stream()
            .filter(event -> WorkflowResumeTesting.pathOf(event).equals("wf@1/parent@1"))
            .collect(onlyElement());
    assertThat(sent.content().get().text()).isEqualTo("approved");
    assertThat(sent.output()).isEmpty();
    assertThat(WorkflowResumeTesting.outputEventAt(events, "wf@1/read@1").output())
        .hasValue("my_value");
  }

  @Test
  public void resume_approvedBodyThatReturnsOnlyAnOutputAfterAnEmptyDelegation_isNotRerun() {
    AtomicInteger runs = new AtomicInteger();
    FunctionNode<Content, Event> parent =
        delegatingToASilentChild(runs, Event.builder().output("dropped").build());
    WorkflowSession session = new WorkflowSession(chain(parent, new AskOnce("review", "review")));
    session.advance(go());
    session.advance(confirmation(PARENT_CONFIRMATION, true));

    session.advance(requestAnswer("review", ImmutableMap.of("ok", true)));

    assertThat(runs.get()).isEqualTo(1);
  }

  @Test
  public void resume_approvedBodyThatWaitsAfterAnEmptyDelegation_asksTheUser() {
    FunctionNode<Content, Event> parent =
        delegatingToASilentChild(new AtomicInteger(), WorkflowResumeTesting.interrupt("ask_1"));
    WorkflowSession session = new WorkflowSession(chain(parent, captureInput("reply")));
    session.advance(go());

    ImmutableList<Event> events = session.turn(confirmation(PARENT_CONFIRMATION, true));

    assertThat(
            events.stream()
                .flatMap(event -> event.functionCalls().stream())
                .map(call -> call.id().orElse("")))
        .contains("ask_1");
    assertThat(WorkflowResumeTesting.pathsOf(events)).doesNotContain("wf@1/reply@1");
  }

  @Test
  public void builder_requireConfirmationPredicateTrue_asks() {
    FunctionNode<Integer, String> pay = pay(amount -> amount > 100);

    ImmutableList<Event> events =
        new WorkflowSession(chain(emitter("amount", 500), pay)).turn(go());

    FunctionCall request = confirmationRequest(events);
    assertThat(request.id()).hasValue(PAY_CONFIRMATION);
    Map<String, Object> args = request.args().orElseThrow();
    assertThat((Map<?, ?>) args.get(RequestInput.PAYLOAD_KEY)).containsEntry("args", 500);
    assertThat(args.get(RequestInput.RESPONSE_SCHEMA_KEY))
        .isEqualTo(
            ImmutableMap.of(
                "type",
                "OBJECT",
                "properties",
                ImmutableMap.of(
                    "hint", ImmutableMap.of("type", "STRING", "nullable", true),
                    "confirmed", ImmutableMap.of("type", "BOOLEAN", "nullable", true),
                    "payload", ImmutableMap.of())));
  }

  @Test
  public void builder_requireConfirmationPredicateFalse_runsTheBodyWithoutAsking() {
    FunctionNode<Integer, String> pay = pay(amount -> amount > 100);

    ImmutableList<Event> events = new WorkflowSession(chain(emitter("amount", 5), pay)).turn(go());

    assertThat(confirmationRequests(events)).isEmpty();
    assertThat(WorkflowResumeTesting.outputEventAt(events, "wf@1/pay@1").output())
        .hasValue("paid 5");
  }

  @Test
  public void builder_requireConfirmationPredicate_runsOncePerAsk() {
    AtomicInteger calls = new AtomicInteger();
    FunctionNode<Integer, String> pay = pay(amount -> calls.incrementAndGet() > 0);
    WorkflowSession session = new WorkflowSession(chain(emitter("amount", 500), pay));
    session.advance(go());

    ImmutableList<Event> events = session.turn(confirmation(PAY_CONFIRMATION, true));

    assertThat(WorkflowResumeTesting.outputEventAt(events, "wf@1/pay@1").output())
        .hasValue("paid 500");
    assertThat(calls.get()).isEqualTo(1);
  }

  @Test
  public void builder_requireConfirmationPredicateThrows_failsTheRunWithoutTheBody() {
    AtomicInteger runs = new AtomicInteger();
    FunctionNode<Content, String> transfer =
        transfer(runs)
            .requireConfirmation((ctx, message) -> {
              throw new IOException("policy unavailable");
            })
            .build();

    RunResult result = run(chain(transfer));

    assertThat(result.errorMessage("IOException")).contains("policy unavailable");
    assertThat(runs.get()).isEqualTo(0);
  }

  @Test
  public void resume_answerThatIsNotAToolConfirmation_failsTheResume() {
    FunctionNode<Content, String> transfer =
        transfer(new AtomicInteger()).requireConfirmation(true).build();
    WorkflowSession session = new WorkflowSession(chain(transfer));
    session.advance(go());
    Content answer = requestAnswer(TRANSFER_CONFIRMATION, ImmutableMap.of("confirmed", "yes"));

    IllegalArgumentException error =
        assertThrows(IllegalArgumentException.class, () -> session.turn(answer));

    assertThat(error.getClass()).isEqualTo(IllegalArgumentException.class);
    assertThat(error)
        .hasMessageThat()
        .startsWith("Validation failed for interrupt " + TRANSFER_CONFIRMATION + ":");
  }

  @Test
  public void resume_confirmationWithAnUndeclaredKey_failsTheResumeBeforeTheNodeRuns() {
    // Arrange
    AtomicInteger runs = new AtomicInteger();
    WorkflowSession session =
        new WorkflowSession(chain(transfer(runs).requireConfirmation(true).build()));
    session.advance(go());
    Content answer =
        requestAnswer(TRANSFER_CONFIRMATION, ImmutableMap.of("confirmed", true, "extra", 1));

    // Act
    IllegalArgumentException error =
        assertThrows(IllegalArgumentException.class, () -> session.turn(answer));

    // Assert
    assertThat(error.getClass()).isEqualTo(IllegalArgumentException.class);
    assertThat(error)
        .hasMessageThat()
        .isEqualTo(
            "Validation failed for interrupt "
                + TRANSFER_CONFIRMATION
                + ": validation error: answer does not match its schema: the value has a key the"
                + " schema does not declare");
    assertThat(runs.get()).isEqualTo(0);
  }

  @Test
  public void resume_confirmationApprovedAsText_runsTheBody() {
    // Arrange
    AtomicInteger runs = new AtomicInteger();
    FunctionNode<Content, String> transfer = transfer(runs).requireConfirmation(true).build();
    WorkflowSession session = new WorkflowSession(chain(transfer, captureInput("reply")));
    session.advance(go());

    // Act
    ImmutableList<Event> events =
        session.turn(requestAnswer(TRANSFER_CONFIRMATION, ImmutableMap.of("confirmed", "true")));

    // Assert
    assertThat(replyInput(events)).isEqualTo("sent");
    assertThat(runs.get()).isEqualTo(1);
  }

  @Test
  public void resume_confirmationRejectedAsText_outputsTheRejectionWithoutTheBody() {
    // Arrange
    AtomicInteger runs = new AtomicInteger();
    FunctionNode<Content, String> transfer = transfer(runs).requireConfirmation(true).build();
    WorkflowSession session = new WorkflowSession(chain(transfer, captureInput("reply")));
    session.advance(go());

    // Act
    ImmutableList<Event> events =
        session.turn(requestAnswer(TRANSFER_CONFIRMATION, ImmutableMap.of("confirmed", "false")));

    // Assert
    assertThat(replyInput(events)).isEqualTo(REJECTED);
    assertThat(runs.get()).isEqualTo(0);
  }

  @Test
  public void builder_requireConfirmation_defaultsRerunOnResumeToTrue() {
    FunctionNode<Content, String> transfer =
        transfer(new AtomicInteger()).requireConfirmation(true).build();

    assertThat(transfer.rerunOnResume()).isTrue();
  }

  @Test
  public void builder_requireConfirmationWithRerunOnResumeFalse_failsAtBuild() {
    FunctionNode.Builder<Content, String> transfer =
        transfer(new AtomicInteger()).rerunOnResume(false).requireConfirmation(true);

    WorkflowConfigurationException error =
        assertThrows(WorkflowConfigurationException.class, transfer::build);

    assertThat(error).hasMessageThat().contains("rerunOnResume(true)");
  }

  @Test
  public void builder_requireConfirmationFalse_clearsAnEarlierPredicate() {
    FunctionNode<Integer, String> pay =
        pay(amount -> true).toBuilder().requireConfirmation(false).build();

    ImmutableList<Event> events =
        new WorkflowSession(chain(emitter("amount", 500), pay)).turn(go());

    assertThat(confirmationRequests(events)).isEmpty();
  }

  @Test
  public void builder_predicateAfterRequireConfirmationTrue_predicateDecides() {
    AtomicInteger runs = new AtomicInteger();
    FunctionNode<Content, String> transfer =
        transfer(runs).requireConfirmation(true).requireConfirmation((ctx, m) -> false).build();

    ImmutableList<Event> events = new WorkflowSession(chain(transfer)).turn(go());

    assertThat(confirmationRequests(events)).isEmpty();
    assertThat(runs.get()).isEqualTo(1);
  }

  @Test
  public void resume_confirmedNull_rejectsTheRun() {
    AtomicInteger runs = new AtomicInteger();
    FunctionNode<Content, String> transfer = transfer(runs).requireConfirmation(true).build();
    WorkflowSession session = new WorkflowSession(chain(transfer, captureInput("reply")));
    session.advance(go());
    Map<String, @Nullable Object> answer = new HashMap<>();
    answer.put("confirmed", null);

    ImmutableList<Event> events = session.turn(requestAnswer(TRANSFER_CONFIRMATION, answer));

    assertThat(replyInput(events)).isEqualTo(REJECTED);
    assertThat(runs.get()).isEqualTo(0);
  }

  @Test
  public void resume_answerWithAHint_bodySeesTheHint() {
    AtomicReference<@Nullable ToolConfirmation> seen = new AtomicReference<>();
    FunctionNode<Content, String> transfer =
        FunctionNodes.builder(Content.class, String.class)
            .name("transfer")
            .requireConfirmation(true)
            .body((ctx, message) -> {
              seen.set(ctx.toolConfirmation().orElse(null));
              return "sent";
            })
            .build();
    WorkflowSession session = new WorkflowSession(chain(transfer));
    session.advance(go());

    session.advance(
        requestAnswer(
            TRANSFER_CONFIRMATION, ImmutableMap.of("confirmed", true, "hint", "under the limit")));

    assertThat(seen.get().hint()).isEqualTo("under the limit");
  }

  @Test
  public void runNode_answerThatIsNotAMap_throwsWorkflowDataException() {
    FunctionNode<Content, String> transfer =
        transfer(new AtomicInteger()).requireConfirmation(true).build();
    Context context =
        nodeContext(transfer, ImmutableMap.of("wf_tool_confirmation:transfer@1", "approved"));
    Flowable<?> run = transfer.runNode(context, null);

    WorkflowDataException error = assertThrows(WorkflowDataException.class, run::blockingFirst);

    assertThat(error)
        .hasMessageThat()
        .isEqualTo(
            "The answer to the confirmation request of node 'transfer' is not a ToolConfirmation.");
  }

  @Test
  public void runNode_answerWithConfirmedThatIsNotABoolean_throwsWorkflowDataException() {
    FunctionNode<Content, String> transfer =
        transfer(new AtomicInteger()).requireConfirmation(true).build();
    Context context =
        nodeContext(
            transfer,
            ImmutableMap.of(
                "wf_tool_confirmation:transfer@1", ImmutableMap.of("confirmed", "yes")));
    Flowable<?> run = transfer.runNode(context, null);

    WorkflowDataException error = assertThrows(WorkflowDataException.class, run::blockingFirst);

    assertThat(error)
        .hasMessageThat()
        .isEqualTo(
            "The answer to the confirmation request of node 'transfer' is not a ToolConfirmation.");
  }

  @Test
  public void runNode_answerWithHintThatIsNotAString_throwsWorkflowDataException() {
    FunctionNode<Content, String> transfer =
        transfer(new AtomicInteger()).requireConfirmation(true).build();
    Context context =
        nodeContext(
            transfer,
            ImmutableMap.of(
                "wf_tool_confirmation:transfer@1", ImmutableMap.of("confirmed", true, "hint", 5)));
    Flowable<?> run = transfer.runNode(context, null);

    WorkflowDataException error = assertThrows(WorkflowDataException.class, run::blockingFirst);

    assertThat(error)
        .hasMessageThat()
        .isEqualTo(
            "The answer to the confirmation request of node 'transfer' is not a ToolConfirmation.");
  }

  @Test
  public void runNode_answerWithAKeyOutsideTheSchema_throwsWorkflowDataException() {
    FunctionNode<Content, String> transfer =
        transfer(new AtomicInteger()).requireConfirmation(true).build();
    Context context =
        nodeContext(
            transfer,
            ImmutableMap.of(
                "wf_tool_confirmation:transfer@1",
                ImmutableMap.of("confirmed", true, "approved", true)));
    Flowable<?> run = transfer.runNode(context, null);

    WorkflowDataException error = assertThrows(WorkflowDataException.class, run::blockingFirst);

    assertThat(error)
        .hasMessageThat()
        .isEqualTo(
            "The answer to the confirmation request of node 'transfer' is not a ToolConfirmation.");
  }

  @Test
  public void toBuilder_requireConfirmationOnANodeFromOf_asks() {
    FunctionNode<Content, String> echo =
        FunctionNodes.of("transfer", Content.class, String.class, (ctx, message) -> "sent");
    FunctionNode<Content, String> confirming = echo.toBuilder().requireConfirmation(true).build();

    ImmutableList<Event> events = new WorkflowSession(chain(confirming)).turn(go());

    assertThat(confirmationRequest(events).id()).hasValue(TRANSFER_CONFIRMATION);
  }

  @Test
  public void toBuilder_nodeWithAConfirmationPredicate_copyAsks() {
    FunctionNode<Integer, String> copy = pay(amount -> amount > 100).toBuilder().build();

    ImmutableList<Event> events =
        new WorkflowSession(chain(emitter("amount", 500), copy)).turn(go());

    assertThat(confirmationRequest(events).id()).hasValue(PAY_CONFIRMATION);
  }

  @Test
  public void toBuilder_rerunOnResume_copiesOnlyAnExplicitValue() {
    FunctionNode<Content, String> derived =
        transfer(new AtomicInteger()).requireConfirmation(true).build();
    FunctionNode<Content, String> explicitTrue =
        transfer(new AtomicInteger()).rerunOnResume(true).requireConfirmation(true).build();
    FunctionNode<Content, String> explicitFalse =
        transfer(new AtomicInteger()).rerunOnResume(false).build();

    FunctionNode<Content, String> derivedCopy =
        derived.toBuilder().requireConfirmation(false).build();
    FunctionNode<Content, String> explicitTrueCopy =
        explicitTrue.toBuilder().requireConfirmation(false).build();
    WorkflowConfigurationException explicitFalseCopyError =
        assertThrows(
            WorkflowConfigurationException.class,
            explicitFalse.toBuilder().requireConfirmation(true)::build);

    assertThat(derivedCopy.rerunOnResume()).isFalse();
    assertThat(explicitTrueCopy.rerunOnResume()).isTrue();
    assertThat(explicitFalseCopyError).hasMessageThat().contains("rerunOnResume(true)");
  }

  @Test
  public void resume_rejectionIntoAStringPort_failsTheSuccessor() {
    FunctionNode<Content, String> transfer =
        transfer(new AtomicInteger()).requireConfirmation(true).build();
    FunctionNode<String, String> read =
        FunctionNodes.of("read", String.class, String.class, (ctx, text) -> text);
    WorkflowSession session = new WorkflowSession(chain(transfer, read));
    session.advance(go());
    Content rejection = confirmation(TRANSFER_CONFIRMATION, false);

    NodeInputValidationException error =
        assertThrows(NodeInputValidationException.class, () -> session.turn(rejection));

    assertThat(error).hasMessageThat().contains("input of node 'read' does not match");
  }

  @Test
  public void resume_rejectionIntoARecordWithRequiredComponents_failsTheSuccessor() {
    FunctionNode<Content, Order> order =
        FunctionNodes.builder(Content.class, Order.class)
            .name("transfer")
            .requireConfirmation(true)
            .body((ctx, message) -> new Order("o1", 1))
            .build();
    FunctionNode<Order, String> describe =
        FunctionNodes.of("describe", Order.class, String.class, (ctx, o) -> o.id());
    WorkflowSession session = new WorkflowSession(chain(order, describe));
    session.advance(go());
    Content rejection = confirmation(TRANSFER_CONFIRMATION, false);

    NodeInputValidationException error =
        assertThrows(NodeInputValidationException.class, () -> session.turn(rejection));

    assertThat(error).hasMessageThat().contains("input of node 'describe' does not match");
  }

  @Test
  public void resume_rejectionIntoARecordOfOptionalComponents_leavesThemUnset() {
    FunctionNode<Content, OptionalNote> note =
        FunctionNodes.builder(Content.class, OptionalNote.class)
            .name("transfer")
            .requireConfirmation(true)
            .body((ctx, message) -> new OptionalNote("ok"))
            .build();
    AtomicReference<@Nullable OptionalNote> seen = new AtomicReference<>();
    FunctionNode<OptionalNote, String> read =
        FunctionNodes.of(
            "read",
            OptionalNote.class,
            String.class,
            (ctx, r) -> {
              seen.set(r);
              return "read";
            });
    WorkflowSession session = new WorkflowSession(chain(note, read));
    session.advance(go());

    session.advance(confirmation(TRANSFER_CONFIRMATION, false));

    assertThat(seen.get()).isEqualTo(new OptionalNote(null));
  }

  @Test
  public void parallelWorkers_confirmingItems_askEachAndRunOnlyTheApprovedOnes() {
    List<Integer> runs = Collections.synchronizedList(new ArrayList<>());
    FunctionNode<Integer, String> pay =
        FunctionNodes.builder(Integer.class, String.class)
            .name("pay")
            .requireConfirmation(true)
            .body((ctx, amount) -> {
              runs.add(amount);
              return "paid " + amount;
            })
            .build();
    WorkflowSession session =
        new WorkflowSession(
            chain(
                emitter("amounts", ImmutableList.of(1, 2)),
                ParallelWorkers.parallelNode(pay),
                captureInput("reply")));
    ImmutableList<Event> asked = session.turn(go());
    session.advance(confirmation("wf_tool_confirmation:wf@1/pay@1/pay@1", true));

    ImmutableList<Event> events =
        session.turn(confirmation("wf_tool_confirmation:wf@1/pay@1/pay@2", false));

    assertThat(
            confirmationRequests(asked).stream()
                .map(call -> call.id().orElseThrow())
                .collect(toImmutableList()))
        .containsExactly(
            "wf_tool_confirmation:wf@1/pay@1/pay@1", "wf_tool_confirmation:wf@1/pay@1/pay@2");
    assertThat(replyInput(events)).isEqualTo(ImmutableList.of("paid 1", REJECTED));
    assertThat(runs).containsExactly(1);
  }

  @Test
  public void runNodeChild_confirmationApproved_runsTheChildOnceAndTheParentOutputsIt() {
    AtomicInteger runs = new AtomicInteger();
    FunctionNode<Content, String> transfer = transfer(runs).requireConfirmation(true).build();
    WorkflowSession session = new WorkflowSession(chain(parent(transfer), captureInput("reply")));
    ImmutableList<Event> asked = session.turn(go());

    ImmutableList<Event> events = session.turn(confirmation(CHILD_TRANSFER_CONFIRMATION, true));

    assertThat(confirmationRequest(asked).id()).hasValue(CHILD_TRANSFER_CONFIRMATION);
    assertThat(replyInput(events)).isEqualTo("sent");
    assertThat(runs.get()).isEqualTo(1);
  }

  @Test
  public void runNodeChild_confirmationRejected_parentOutputsTheRejectionWithoutTheChildBody() {
    AtomicInteger runs = new AtomicInteger();
    FunctionNode<Content, String> transfer = transfer(runs).requireConfirmation(true).build();
    WorkflowSession session = new WorkflowSession(chain(parent(transfer), captureInput("reply")));
    session.advance(go());

    ImmutableList<Event> events = session.turn(confirmation(CHILD_TRANSFER_CONFIRMATION, false));

    assertThat(replyInput(events)).isEqualTo(REJECTED);
    assertThat(runs.get()).isEqualTo(0);
  }

  record OptionalNote(@Nullable String note) {}

  /** Returns a builder for a node {@code transfer} that counts its runs and outputs "sent". */
  private static FunctionNode.Builder<Content, String> transfer(AtomicInteger runs) {
    return FunctionNodes.builder(Content.class, String.class)
        .name("transfer")
        .body((ctx, message) -> {
          runs.incrementAndGet();
          return "sent";
        });
  }

  /** Returns a node {@code parent} that runs {@code child} on its input and outputs its output. */
  private static FunctionNode<Content, Object> parent(Node child) {
    return FunctionNodes.builder(Content.class, Object.class)
        .name("parent")
        .rerunOnResume(true)
        .body((ctx, message) -> ctx.runNode(child, message).blockingGet())
        .build();
  }

  /**
   * Returns a node {@code parent} that requires confirmation and, once approved, gives its output
   * to a child that outputs nothing, then returns {@code event}; {@code runs} counts its body's
   * runs.
   */
  private static FunctionNode<Content, Event> delegatingToASilentChild(
      AtomicInteger runs, Event event) {
    FunctionNode<Void, String> child =
        FunctionNodes.of("child", Void.class, String.class, (ctx, unused) -> null);
    return FunctionNodes.builder(Content.class, Event.class)
        .name("parent")
        .requireConfirmation(true)
        .body((ctx, message) -> {
          runs.incrementAndGet();
          Object unused =
              ctx.runNode(child, null, RunNodeConfig.builder().useAsOutput(true).build())
                  .blockingGet();
          return event;
        })
        .build();
  }

  /** Returns the context of a run of node {@code transfer} that resumes with {@code answers}. */
  private static Context nodeContext(Node node, Map<String, @Nullable Object> answers) {
    return new Context(
        TestUtils.createInvocationContext(TestUtils.createRootAgent()),
        NodeExecutionState.builder()
            .node(node)
            .eventSink((event, nodeFailure) -> Completable.complete())
            .runId("1")
            .resumeInputs(answers)
            .build());
  }

  /** Returns a node {@code pay} that asks for confirmation when {@code asks} accepts the amount. */
  private static FunctionNode<Integer, String> pay(Predicate<Integer> asks) {
    return FunctionNodes.builder(Integer.class, String.class)
        .name("pay")
        .requireConfirmation((ctx, amount) -> asks.test(amount))
        .body((ctx, amount) -> "paid " + amount)
        .build();
  }

  private static Content confirmation(String interruptId, boolean confirmed) {
    return requestAnswer(interruptId, ImmutableMap.of("confirmed", confirmed));
  }

  private static ImmutableList<FunctionCall> confirmationRequests(List<Event> events) {
    return events.stream()
        .flatMap(event -> event.functionCalls().stream())
        .filter(call -> call.id().orElse("").startsWith("wf_tool_confirmation:"))
        .collect(toImmutableList());
  }

  private static FunctionCall confirmationRequest(List<Event> events) {
    return confirmationRequests(events).stream().collect(onlyElement());
  }

  /** A node that asks for input {@code interruptId}, then outputs its input under "received". */
  private record AskOnce(String name, String interruptId) implements Node {

    @Override
    public boolean rerunOnResume() {
      return true;
    }

    @Override
    public Flowable<?> runNode(Context context, @Nullable Object nodeInput) {
      return context.resumeInputs().containsKey(interruptId)
          ? Flowable.just(Collections.singletonMap("received", nodeInput))
          : Flowable.just(RequestInput.builder().interruptId(interruptId).build());
    }
  }

  private static Optional<Schema> inputSchema(Class<?> type) {
    return FunctionNodes.of("n", type, Void.class, (ctx, input) -> null).inputSchema();
  }

  private static Optional<Schema> inputSchema(TypeReference<?> type) {
    return FunctionNodes.of("n", type, Void.class, (ctx, input) -> null).inputSchema();
  }

  private static ImmutableList<String> requiredInputKeys(Class<?> type) {
    return ImmutableList.copyOf(
        inputSchema(type).orElseThrow().required().orElse(ImmutableList.of()));
  }

  private static Optional<Schema> outputSchema(Class<?> type) {
    return FunctionNodes.of("n", Void.class, type, (ctx, input) -> null).outputSchema();
  }

  private static Schema typed(Type.Known type) {
    return Schema.builder().type(type).build();
  }

  private static Schema nullable(Schema schema) {
    return schema.toBuilder().nullable(true).build();
  }

  private static Schema object(ImmutableMap<String, Schema> properties, String... required) {
    Schema.Builder object = Schema.builder().type(Type.Known.OBJECT).properties(properties);
    return (required.length == 0 ? object : object.required(required)).build();
  }

  /**
   * Outputs {@code value} from a node typed as its class into a successor typed the same, and
   * returns what the node wrote and what the successor read as {@code "Class:value"}, or {@code
   * "fails"} when the successor rejects it.
   */
  private static <T> Object roundTrip(T value) {
    @SuppressWarnings("unchecked") // The class of a value is its type.
    Class<T> type = (Class<T>) value.getClass();
    FunctionNode<Content, T> write =
        FunctionNodes.of("write", Content.class, type, (ctx, m) -> value);
    RunResult result = run(chain(write, describing(type)));
    return result.error() != null
        ? failure(result)
        : ImmutableList.of(result.outputAt("wf@1/write@1"), result.outputAt("wf@1/read@1"));
  }

  /** An input, the port class it goes to, and what {@link #readWith} returns for them. */
  private record Case(Object input, Class<?> port, String reads) {
    /** The input, with a string in quotes, and the port, as a table key. */
    String key() {
      return (input instanceof String ? "\"" + input + "\"" : String.valueOf(input))
          + " -> "
          + port.getSimpleName();
    }
  }

  /** Maps each case's key to what {@link #readWith} returns; a repeated key throws. */
  private static ImmutableMap<String, Object> readAll(ImmutableList<Case> cases) {
    return cases.stream()
        .collect(toImmutableMap(Case::key, c -> readWith(c.input(), describing(c.port()))));
  }

  /** Maps each case's key to what it says {@link #readWith} returns. */
  private static ImmutableMap<String, Object> expected(ImmutableList<Case> cases) {
    return cases.stream().collect(toImmutableMap(Case::key, Case::reads));
  }

  /** Feeds {@code value} to {@code node} and returns its output, or "fails". */
  private static @Nullable Object readWith(Object value, Node node) {
    RunResult result = run(chain(emitter("make", value), node));
    return result.error() != null ? failure(result) : result.outputAt("wf@1/" + node.name() + "@1");
  }

  /** Returns "fails" for a run whose port rejected its input, and any other error as it is. */
  private static Object failure(RunResult result) {
    return result.error() instanceof NodeInputValidationException ? "fails" : result.error();
  }

  /** Returns a node named {@code read} that outputs its input as {@code "Class:value"}. */
  private static <T> FunctionNode<T, String> describing(Class<T> type) {
    return FunctionNodes.of(
        "read", type, String.class, (ctx, in) -> in.getClass().getSimpleName() + ":" + in);
  }

  /** Returns a node named {@code count} that outputs {@code value} as a {@code type}. */
  private static <T> FunctionNode<Content, T> constant(Class<T> type, T value) {
    return FunctionNodes.of("count", Content.class, type, (ctx, message) -> value);
  }

  /** Returns a node named {@code plain} that outputs the BigDecimal it gets as plain text. */
  private static FunctionNode<BigDecimal, String> plainDecimal() {
    return FunctionNodes.of("plain", BigDecimal.class, String.class, (ctx, n) -> n.toPlainString());
  }

  /** Returns a node named {@code half} that halves a {@code Double}. */
  private static FunctionNode<Double, Double> halving() {
    return FunctionNodes.of("half", Double.class, Double.class, (ctx, n) -> n / 2);
  }

  /**
   * Returns a node named {@code count} that outputs its input's "count" as {@code "Class:value"}.
   */
  private static FunctionNode<Map<String, Object>, String> counting() {
    return FunctionNodes.of(
        "count",
        new TypeReference<Map<String, Object>>() {},
        String.class,
        (ctx, in) -> {
          Object count = in.get("count");
          return count.getClass().getSimpleName() + ":" + count;
        });
  }

  /** Returns a model message with a thought part before its {@code answer}. */
  private static Content answerWithThoughts(String answer) {
    return Content.builder()
        .role("model")
        .parts(
            Part.builder().text("Let me think first.").thought(true).build(), Part.fromText(answer))
        .build();
  }

  /** Returns a node named {@code reply} that returns a Content saying "hi". */
  private static FunctionNode<Content, Content> reply() {
    return FunctionNodes.of(
        "reply", Content.class, Content.class, (ctx, m) -> Content.fromParts(Part.fromText("hi")));
  }

  /** Returns a node named {@code full} that returns a {@link FullOrder} with a note. */
  private static FunctionNode<Content, FullOrder> fullOrder() {
    return FunctionNodes.of(
        "full", Content.class, FullOrder.class, (ctx, m) -> new FullOrder("a1", 9.5, "rush"));
  }

  private static FunctionNode<Content, List<FullOrder>> fullOrders() {
    return FunctionNodes.of(
        "fulls",
        Content.class,
        new TypeReference<List<FullOrder>>() {},
        (ctx, m) -> ImmutableList.of(new FullOrder("a1", 9.5, "rush")));
  }

  /** Returns a node {@code constant} that returns {@code value} under {@code {"enum": [value]}}. */
  private static FunctionNode<Content, String> untypedEnumNode(String value) {
    return FunctionNodes.builder(Content.class, String.class)
        .name("constant")
        .outputSchema(Schema.builder().enum_(value).build())
        .body((ctx, message) -> value)
        .build();
  }

  /** Returns a workflow named {@code wf} that runs {@code nodes} in sequence from START. */
  private static Workflow chain(Node... nodes) {
    List<Edge> edges = new ArrayList<>();
    Node previous = Start.INSTANCE;
    for (Node node : nodes) {
      edges.add(new Edge(previous, node));
      previous = node;
    }
    return Workflow.builder().name("wf").edges(edges.toArray(new Edge[0])).build();
  }

  /** Returns a node {@code starter} that saves its context into {@code saved}, then outputs. */
  private static Node contextSaver(AtomicReference<Context> saved) {
    return new Node() {
      @Override
      public String name() {
        return "starter";
      }

      @Override
      public boolean rerunOnResume() {
        return true;
      }

      @Override
      public Flowable<?> runNode(Context context, @Nullable Object nodeInput) {
        saved.set(context);
        return Flowable.just("starter out");
      }
    };
  }

  /** Returns a node {@code asker} with a {@code type} output that asks for input as {@code id}. */
  private static <O> FunctionNode<Content, O> asker(Class<O> type, String id) {
    return FunctionNodes.of(
        "asker", Content.class, type, (ctx, message) -> FunctionNodes.requestInput(id, "?"));
  }

  /**
   * Returns a node {@code router} whose body gives its output to a child {@code child} that outputs
   * {@code childOutput}, and returns nothing itself.
   */
  private static <O> FunctionNode<Content, O> delegating(Class<O> outputType, Object childOutput) {
    return FunctionNodes.builder(Content.class, outputType)
        .name("router")
        .rerunOnResume(true)
        .body((ctx, message) -> {
          Object unused =
              ctx.runNode(
                      emitter("child", childOutput),
                      null,
                      RunNodeConfig.builder().useAsOutput(true).build())
                  .blockingGet();
          return null;
        })
        .build();
  }

  /** Returns a node named {@code child} that reads an Order and counts its runs. */
  private static FunctionNode<Order, String> countingOrderNode(AtomicInteger runs) {
    return FunctionNodes.of(
        "child",
        Order.class,
        String.class,
        (ctx, order) -> {
          runs.incrementAndGet();
          return order.id();
        });
  }

  /** Returns a node named {@code parent} that runs {@code child} on {@code input}. */
  private static FunctionNode<Content, Void> handing(Object input, Node child) {
    return FunctionNodes.builder(Content.class, Void.class)
        .name("parent")
        .rerunOnResume(true)
        .body((ctx, message) -> {
          Object unused = ctx.runNode(child, input).blockingGet();
          return null;
        })
        .build();
  }

  private static RunResult run(Node root) {
    return run(root, /* scheduler= */ null, new InMemorySessionService());
  }

  private static RunResult run(Node root, @Nullable Scheduler scheduler) {
    return run(root, scheduler, new InMemorySessionService());
  }

  /** Runs {@code root} as an app's root node through a {@link Runner} on a "go" message. */
  private static RunResult run(
      Node root, @Nullable Scheduler scheduler, BaseSessionService sessionService) {
    return run(root, scheduler, sessionService, Content.fromParts(Part.fromText("go")));
  }

  private static RunResult run(Node root, Content message) {
    return run(root, /* scheduler= */ null, new InMemorySessionService(), message);
  }

  private static RunResult run(
      Node root,
      @Nullable Scheduler scheduler,
      BaseSessionService sessionService,
      Content message) {
    return run(root, scheduler, sessionService, message, event -> {});
  }

  /** Like {@link #run(Node, Scheduler)}, passing each event to {@code onEvent} as it arrives. */
  private static RunResult run(Node root, @Nullable Scheduler scheduler, Consumer<Event> onEvent) {
    return run(
        root,
        scheduler,
        new InMemorySessionService(),
        Content.fromParts(Part.fromText("go")),
        onEvent);
  }

  private static RunResult run(
      Node root,
      @Nullable Scheduler scheduler,
      BaseSessionService sessionService,
      Content message,
      Consumer<Event> onEvent) {
    Runner runner = runner(root, scheduler, sessionService);
    Session session = runner.sessionService().createSession(APP, USER).blockingGet();
    List<Event> events = new ArrayList<>();
    AtomicReference<Throwable> error = new AtomicReference<>();
    runner
        .runAsync(USER, session.id(), message)
        .timeout(30, SECONDS)
        .doOnNext(onEvent::accept)
        .blockingSubscribe(events::add, error::set);
    return new RunResult(ImmutableList.copyOf(events), error.get());
  }

  /** Like {@link #run(Node)}, but on a message with {@code text} instead of "go". */
  private static RunResult runOn(Node root, String text) {
    return run(root, Content.fromParts(Part.fromText(text)));
  }

  /** Runs {@code node} alone on a message with {@code text} and returns its output. */
  private static @Nullable Object outputOn(Node node, String text) {
    RunResult result = runOn(chain(node), text);
    result.assertCompleted();
    return result.outputAt("wf@1/" + node.name() + "@1");
  }

  /**
   * Subscribes {@code subscriber} to a run of {@code root} on {@code caller}'s thread with a
   * trampoline scheduler, interrupting that thread first if {@code interruptFirst}. Returns a
   * future of whether the thread is interrupted once {@code subscribe} returns.
   */
  private static Future<Boolean> runInline(
      ExecutorService caller, Node root, boolean interruptFirst, TestSubscriber<Event> subscriber) {
    Runner runner = runner(root, Schedulers.trampoline());
    Session session = runner.sessionService().createSession(APP, USER).blockingGet();
    return caller.submit(() -> {
      if (interruptFirst) {
        Thread.currentThread().interrupt();
      }
      runner
          .runAsync(USER, session.id(), Content.fromParts(Part.fromText("go")))
          .subscribe(subscriber);
      return Thread.interrupted();
    });
  }

  private static Runner runner(Node root, @Nullable Scheduler scheduler) {
    return runner(root, scheduler, new InMemorySessionService());
  }

  private static Runner runner(
      Node root, @Nullable Scheduler scheduler, BaseSessionService sessionService) {
    return Runner.builder()
        .app(App.builder().name(APP).rootNode(root).build())
        .sessionService(sessionService)
        .scheduler(scheduler)
        .build();
  }

  /** Runs {@code check} on its own thread, for a bounded time, with each Runner scheduler. */
  private static void onEveryScheduler(SchedulerCheck check) throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(2);
    ExecutorService checks = Executors.newCachedThreadPool();
    try {
      for (Scheduler scheduler :
          ImmutableList.of(
              Schedulers.io(),
              Schedulers.trampoline(),
              Schedulers.single(),
              Schedulers.from(pool),
              DIRECT)) {
        Future<?> done =
            checks.submit(() -> {
              check.run(scheduler);
              return null;
            });
        try {
          done.get(20, SECONDS);
        } catch (ExecutionException | TimeoutException e) {
          throw new AssertionError("on " + scheduler + ": " + e.getMessage(), e);
        }
      }
    } finally {
      checks.shutdownNow();
      pool.shutdownNow();
    }
  }

  private interface SchedulerCheck {
    void run(Scheduler scheduler) throws Exception;
  }

  /** Returns a node named {@code name} that runs {@code body} on the user's message. */
  private static FunctionNode<Content, Object> node(String name, NodeBody<Content, Object> body) {
    return FunctionNodes.of(name, Content.class, Object.class, body);
  }

  /**
   * Returns {@link #node}, on {@code Schedulers.io()} if {@code runnerScheduler} runs work inline,
   * since an emitting body cannot.
   */
  private static FunctionNode<Content, Object> emittingNode(
      Scheduler runnerScheduler, String name, NodeBody<Content, Object> body) {
    if (runnerScheduler != Schedulers.trampoline() && runnerScheduler != DIRECT) {
      return node(name, body);
    }
    return FunctionNodes.builder(Content.class, Object.class)
        .name(name)
        .scheduler(Schedulers.io())
        .body(body)
        .build();
  }

  private static Content text(String text) {
    return Content.fromParts(Part.fromText(text));
  }

  /**
   * Has {@code helper} emit an event and report the call's outcome to {@code outcome}, then waits
   * up to 10 seconds for that call without heeding interrupts.
   */
  private static String awaitHelperEmit(
      Context ctx, ExecutorService helper, CompletableFuture<String> outcome) throws Exception {
    Future<?> call = helper.submit(() -> outcome.complete(emitOutcome(ctx, "from the helper")));
    Uninterruptibles.getUninterruptibly(call, 10, SECONDS);
    return "dropped";
  }

  /** Emits {@code text} and returns "returned", or the simple name of what the call threw. */
  private static String emitOutcome(Context ctx, String text) {
    try {
      ctx.emit(text(text));
      return "returned";
    } catch (RuntimeException e) {
      return e.getClass().getSimpleName();
    }
  }

  /** Returns the event's text or output, whichever it carries. */
  private static String describe(Event event) {
    return event.content().map(Content::text).orElse("") + event.output().orElse("");
  }

  /** A session service that stores each slow node event {@code delay} late, on {@code appendOn}. */
  private static final class SlowStore implements BaseSessionService {
    private final InMemorySessionService delegate = new InMemorySessionService();
    private final Scheduler appendOn;
    private final Duration delay;
    private final Predicate<Event> slow;
    final List<String> storedTexts = new CopyOnWriteArrayList<>();
    final Semaphore appendsStarted = new Semaphore(0);

    SlowStore(Scheduler appendOn, Duration delay) {
      this(appendOn, delay, event -> true);
    }

    SlowStore(Scheduler appendOn, Duration delay, Predicate<Event> slow) {
      this.appendOn = appendOn;
      this.delay = delay;
      this.slow = slow;
    }

    @Override
    public Single<Event> appendEvent(Session session, Event event) {
      if (event.nodeInfo().isEmpty() || !slow.test(event)) {
        return delegate.appendEvent(session, event);
      }
      appendsStarted.release();
      return Single.timer(delay.toMillis(), MILLISECONDS, appendOn)
          .flatMap(unused -> delegate.appendEvent(session, event))
          .doOnSuccess(unused -> storedTexts.add(describe(event)));
    }

    // BaseSessionService's only abstract createSession overload is deprecated.
    @SuppressWarnings("deprecation")
    @Override
    public Single<Session> createSession(
        String appName,
        String userId,
        @Nullable ConcurrentMap<String, Object> state,
        @Nullable String sessionId) {
      return delegate.createSession(appName, userId, state, sessionId);
    }

    @Override
    public Maybe<Session> getSession(
        String appName, String userId, String sessionId, Optional<GetSessionConfig> config) {
      return delegate.getSession(appName, userId, sessionId, config);
    }

    @Override
    public Single<ListSessionsResponse> listSessions(String appName, String userId) {
      return delegate.listSessions(appName, userId);
    }

    @Override
    public Completable deleteSession(String appName, String userId, String sessionId) {
      return delegate.deleteSession(appName, userId, sessionId);
    }

    @Override
    public Single<ListEventsResponse> listEvents(String appName, String userId, String sessionId) {
      return delegate.listEvents(appName, userId, sessionId);
    }
  }

  /**
   * Runs {@code root} as {@link #run(Node, Scheduler)} does on threads started as needed, then
   * waits up to 10 s for each of {@code awaited}, and up to 10 s more for the threads to stop.
   */
  private static RunResult runOnFreshThreads(Node root, CountDownLatch... awaited)
      throws InterruptedException {
    ExecutorService executor = Executors.newCachedThreadPool();
    try {
      RunResult result = run(root, Schedulers.from(executor));
      for (CountDownLatch latch : awaited) {
        assertThat(latch.await(10, SECONDS)).isTrue();
      }
      return result;
    } finally {
      executor.shutdownNow();
      // So the test sees all the threads did, such as an error they report as they finish.
      var unused = executor.awaitTermination(10, SECONDS);
    }
  }

  /**
   * Returns a workflow "inner" whose node "first" sleeps through any interrupt for {@code
   * firstSleep} before "second" runs; both record themselves in {@code timeline}.
   */
  private static Workflow firstThenSecond(
      Duration firstSleep,
      List<String> timeline,
      CountDownLatch firstStarted,
      CountDownLatch firstEnded,
      CountDownLatch secondStarted) {
    FunctionNode<Object, String> first =
        FunctionNodes.of(
            "first",
            Object.class,
            String.class,
            (ctx, in) -> {
              firstStarted.countDown();
              Uninterruptibles.sleepUninterruptibly(firstSleep);
              timeline.add("first end");
              firstEnded.countDown();
              return "first out";
            });
    FunctionNode<Object, String> second =
        FunctionNodes.of(
            "second",
            Object.class,
            String.class,
            (ctx, in) -> {
              timeline.add("second");
              secondStarted.countDown();
              return "second out";
            });
    return Workflow.builder()
        .name("inner")
        .edges(new Edge(Start.INSTANCE, first), new Edge(first, second))
        .build();
  }

  /** The target of a {@link FunctionTool} whose first call blocks on subscribe until disposed. */
  public static final class CancelableTool {
    final List<String> timeline = new CopyOnWriteArrayList<>();
    private final AtomicInteger calls = new AtomicInteger();

    public Single<String> call() {
      int call = calls.incrementAndGet();
      if (call > 1) {
        return Single.fromCallable(() -> {
          timeline.add("start " + call);
          return "retried";
        });
      }
      return Single.create(emitter -> {
        timeline.add("start 1");
        CountDownLatch disposed = new CountDownLatch(1);
        emitter.setCancellable(() -> {
          timeline.add("canceled 1");
          disposed.countDown();
        });
        boolean released = Uninterruptibles.awaitUninterruptibly(disposed, 5, SECONDS);
        timeline.add(released ? "released 1" : "not released 1");
      });
    }
  }

  /**
   * Returns a custom node named {@code name} that emits nothing, counts down {@code started} once
   * it runs, and whose cleanup throws when it is canceled, as a connection that fails to close
   * does.
   */
  private static Node cleanupThrowingNode(String name, NodeConfig config, CountDownLatch started) {
    return new Node() {
      @Override
      public String name() {
        return name;
      }

      @Override
      public NodeConfig config() {
        return config;
      }

      @Override
      public Flowable<?> runNode(Context context, @Nullable Object nodeInput) {
        return Flowable.create(
            emitter -> {
              emitter.setDisposable(
                  Disposable.fromAction(() -> {
                    throw new IOException("connection reset");
                  }));
              started.countDown();
            },
            BackpressureStrategy.BUFFER);
      }
    };
  }

  /**
   * Returns a tool "call" that waits for an answer on a connection, which it closes when canceled.
   * The close throws, as a client's close can while a read is in flight.
   */
  private static BaseTool cleanupThrowingTool(CountDownLatch started) {
    return new BaseTool("call", "Waits for an answer that does not come.") {
      @Override
      public Single<Map<String, Object>> runAsync(
          Map<String, Object> args, ToolContext toolContext) {
        return Single.create(emitter -> {
          emitter.setDisposable(
              Disposable.fromAction(() -> {
                throw new IOException("connection reset");
              }));
          started.countDown();
        });
      }
    };
  }

  /** The target of a {@link FunctionTool} whose calls run a {@link StubbornBody} on subscribe. */
  public static final class StubbornTool {
    final StubbornBody body = new StubbornBody();

    public Single<String> call() {
      return Single.fromCallable(body::run);
    }
  }

  /**
   * A body that records "start N" and "end 1". Its first run ignores the interrupt and returns once
   * a second run starts, or after 1 s, so a second run that overlaps it records its start first.
   */
  private static final class StubbornBody implements NodeBody<Object, String> {
    final List<String> timeline = new CopyOnWriteArrayList<>();
    final CountDownLatch firstStarted = new CountDownLatch(1);
    final CountDownLatch firstReturned = new CountDownLatch(1);
    private final CountDownLatch secondStarted = new CountDownLatch(1);
    private final AtomicInteger runs = new AtomicInteger();

    @Override
    public String apply(Context context, @Nullable Object input) {
      return run();
    }

    String run() {
      int run = runs.incrementAndGet();
      timeline.add("start " + run);
      if (run > 1) {
        secondStarted.countDown();
        return "retried";
      }
      firstStarted.countDown();
      var unused = Uninterruptibles.awaitUninterruptibly(secondStarted, 1, SECONDS);
      timeline.add("end 1");
      firstReturned.countDown();
      return "late";
    }
  }

  /** The events a run streamed and the error it failed with, if any. */
  private record RunResult(ImmutableList<Event> events, @Nullable Throwable error) {

    void assertCompleted() {
      assertWithMessage("the run's error").that(error).isNull();
    }

    ImmutableList<Event> eventsAt(String nodePath) {
      return events.stream()
          .filter(e -> pathOf(e).equals(nodePath))
          .collect(ImmutableList.toImmutableList());
    }

    @Nullable Object outputAt(String nodePath) {
      return outputEventAt(nodePath).output().get();
    }

    /** Returns the output at {@code nodePath} as a session read back from JSON holds it. */
    @Nullable Object storedOutputAt(String nodePath) {
      return Event.fromJson(outputEventAt(nodePath).toJson()).output().orElse(null);
    }

    /**
     * Asserts that the run has one error event, with {@code errorCode}, and returns its message.
     */
    String errorMessage(String errorCode) {
      Event error = events.stream().filter(e -> e.errorCode().isPresent()).collect(onlyElement());
      assertThat(error.errorCode()).hasValue(new FinishReason(errorCode));
      return error.errorMessage().get();
    }

    Event outputEventAt(String nodePath) {
      return events.stream()
          .filter(e -> pathOf(e).equals(nodePath) && e.output().isPresent())
          .collect(onlyElement());
    }

    private static String pathOf(Event event) {
      return event.nodeInfo().map(NodeInfo::path).orElse("");
    }
  }
}
