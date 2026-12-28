package com.google.adk.sessions;

import static com.google.common.truth.Truth.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

import com.google.adk.events.Event;
import com.google.adk.utils.PropertiesHelper;
import com.google.common.collect.ImmutableList;
import com.google.genai.types.Content;
import com.google.genai.types.Part;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;
import org.mockito.MockedStatic;

/** Runs the real append and save code against a JDBC driver that records each executed insert. */
@RunWith(JUnit4.class)
public final class PostgresSessionAppendTest {
  private static final String URL = "jdbc:recording:session-append";

  /** Every executed insert: the table name followed by the first bound string. */
  private final List<String> inserts = new ArrayList<>();

  private String savedEventData;
  private String storedEventData;
  private Driver driver;
  private MockedStatic<PropertiesHelper> properties;

  @Before
  public void setUp() throws Exception {
    PropertiesHelper helper = mock(PropertiesHelper.class);
    when(helper.getValue("db_url")).thenReturn(URL);
    when(helper.getValue("db_user")).thenReturn("user");
    when(helper.getValue("db_password")).thenReturn("password");
    when(helper.getValue("use_redis")).thenReturn("false");
    when(helper.getValue("use_kafka")).thenReturn("false");
    when(helper.getValue("redis_uri")).thenReturn("redis://localhost:6379");
    properties = mockStatic(PropertiesHelper.class);
    properties.when(PropertiesHelper::getInstance).thenReturn(helper);

    Connection connection = mock(Connection.class);
    when(connection.prepareStatement(anyString()))
        .thenAnswer(call -> statement(call.getArgument(0)));
    driver = mock(Driver.class);
    when(driver.connect(org.mockito.ArgumentMatchers.eq(URL), org.mockito.ArgumentMatchers.any()))
        .thenReturn(connection);
    DriverManager.registerDriver(driver);
  }

  @After
  public void tearDown() throws Exception {
    DriverManager.deregisterDriver(driver);
    properties.close();
  }

  private PreparedStatement statement(String sql) throws Exception {
    PreparedStatement statement = mock(PreparedStatement.class);
    Map<Integer, String> bound = new HashMap<>();
    org.mockito.Mockito.doAnswer(
            call -> bound.put(call.getArgument(0), call.getArgument(1)))
        .when(statement)
        .setString(anyInt(), org.mockito.ArgumentMatchers.any());
    if (sql.startsWith("INSERT INTO ")) {
      String table = sql.split(" ")[2];
      when(statement.executeUpdate())
          .thenAnswer(
              call -> {
                inserts.add(table + ":" + bound.get(1));
                if (table.equals("sessions")) {
                  savedEventData = bound.get(6);
                }
                return 1;
              });
    } else {
      ResultSet row = mock(ResultSet.class);
      when(row.next()).thenReturn(true);
      when(row.getString("id")).thenReturn("s1");
      when(row.getString("app_name")).thenReturn("app");
      when(row.getString("user_id")).thenReturn("user");
      when(row.getString("state")).thenReturn("{}");
      when(row.getString("event_data")).thenAnswer(call -> storedEventData);
      when(row.getTimestamp("last_update_time")).thenReturn(new Timestamp(0));
      when(statement.executeQuery()).thenReturn(row);
    }
    return statement;
  }

  private static Event event(String id) {
    return Event.builder()
        .id(id)
        .author("user")
        .invocationId("inv")
        .content(Content.fromParts(Part.fromText("text of " + id)))
        .build();
  }

  @Test
  public void appendingAnEventInsertsOnlyThatEvent() throws Exception {
    ImmutableList<Event> history = ImmutableList.of(event("e1"), event("e2"), event("e3"));
    storedEventData = new org.json.JSONObject().put("events", history.toString()).toString();
    Session session = Session.builder("s1").appName("app").userId("user").build();

    new PostgresSessionService().appendEvent(session, event("e4")).blockingGet();

    assertThat(inserts)
        .containsExactly("sessions:s1", "events:e4", "event_content_parts:e4")
        .inOrder();
    for (String id : ImmutableList.of("e1", "e2", "e3", "e4")) {
      assertThat(savedEventData).contains(id);
    }
  }
}
