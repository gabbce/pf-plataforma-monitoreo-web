package ar.edu.utn.frsf.pfc.records.web;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Instant;
import java.util.List;

import jakarta.servlet.http.Cookie;

import ar.edu.utn.frsf.pfc.records.station.WebMachineAccessClient;
import ar.edu.utn.frsf.pfc.records.storage.DataRecord;
import ar.edu.utn.frsf.pfc.records.storage.MeasurementReads;
import ar.edu.utn.frsf.pfc.records.storage.MeasurementReads.HistoryPage;
import ar.edu.utn.frsf.pfc.records.storage.WorkSessionReads;
import ar.edu.utn.frsf.pfc.records.storage.WorkSessionReads.Detail;
import ar.edu.utn.frsf.pfc.records.storage.WorkSessionReads.SessionPage;
import ar.edu.utn.frsf.pfc.records.storage.WorkSessionReads.Summary;
import ar.edu.utn.frsf.pfc.records.storage.WorkSessionStore.State;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import static ar.edu.utn.frsf.pfc.records.station.WebMachineAccessClient.Decision.ACCESS_DENIED;
import static ar.edu.utn.frsf.pfc.records.station.WebMachineAccessClient.Decision.ALLOWED;
import static ar.edu.utn.frsf.pfc.records.station.WebMachineAccessClient.Decision.SESSION_REQUIRED;
import static ar.edu.utn.frsf.pfc.records.station.WebMachineAccessClient.Decision.UNAVAILABLE;
import static java.math.BigInteger.ONE;
import static org.hamcrest.Matchers.nullValue;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(controllers = WorkSessionsController.class)
class WorkSessionsControllerTests {

    private static final String CHASSIS = "000123";
    private static final String PATH = "/api/v1/machines/" + CHASSIS + "/work-sessions";
    private static final String ID = "b6ce963e-92d1-4ca2-8fe3-e4c859bb858b";
    private static final String LATEST = PATH + "/latest";
    private static final String DETAIL = PATH + "/" + ID;
    private static final String READINGS = DETAIL + "/measurements/latest";
    private static final String HISTORY = DETAIL + "/measurements/history";
    private static final String TOKEN = "a".repeat(43);
    private static final String RPM = "engine.rpm";
    private static final Instant FROM = Instant.parse("2026-01-15T12:00:00.123456789Z");
    private static final Instant TO = FROM.plusSeconds(3600);
    private static final Instant CUT = TO.plusSeconds(1);

    @Autowired
    private MockMvc mvc;

    @MockitoBean
    private WebMachineAccessClient access;

    @MockitoBean
    private WorkSessionReads reads;

    private static MockHttpServletRequestBuilder request(String path) {
        return get(path).cookie(new Cookie("PFC_SESSION", TOKEN));
    }

    private static MockHttpServletRequestBuilder history() {
        return request(HISTORY).param("definitionId", RPM);
    }

    private ResultActions success(MockHttpServletRequestBuilder request) throws Exception {
        return mvc.perform(request).andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(jsonPath("$.asOf").value(CUT.toString()));
    }

    private ResultActions problem(MockHttpServletRequestBuilder request, int expected, String code) throws Exception {
        return mvc.perform(request).andExpect(status().is(expected))
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(jsonPath("$.status").value(expected))
                .andExpect(jsonPath("$.code").value(code))
                .andExpect(jsonPath("$.detail").doesNotExist())
                .andExpect(jsonPath("$.session").doesNotHaveJsonPath())
                .andExpect(jsonPath("$.items").doesNotHaveJsonPath());
    }

    @Test
    void preservesChassisAndDefaultsAndReauthorizesEveryPage() throws Exception {
        var session = new Summary(ID, State.IN_PROGRESS, FROM, null, null);
        when(access.check(CHASSIS, TOKEN)).thenReturn(ALLOWED, ACCESS_DENIED);
        when(reads.list(CHASSIS, null, null, ONE, 20, null))
                .thenReturn(new SessionPage(CUT, ONE, 20, 1, List.of(session)));
        success(request(PATH))
                .andExpect(jsonPath("$.items[0].workSessionId").value(ID))
                .andExpect(jsonPath("$.items[0].status").value("IN_PROGRESS"))
                .andExpect(jsonPath("$.items[0].endedAt").value(nullValue()))
                .andExpect(jsonPath("$.items[0].durationSeconds").value(nullValue()))
                .andExpect(jsonPath("$.items[0].sessionSequence").doesNotHaveJsonPath())
                .andExpect(jsonPath("$.items[0].sequence").doesNotHaveJsonPath());
        problem(request(PATH).param("page", "2").param("asOf", CUT.toString()), 403, "ACCESS_DENIED");
        var ordered = inOrder(access, reads);
        ordered.verify(access).check(CHASSIS, TOKEN);
        ordered.verify(reads).list(CHASSIS, null, null, ONE, 20, null);
        ordered.verify(access).check(CHASSIS, TOKEN);
        ordered.verifyNoMoreInteractions();
    }

    @Test
    void passesExactDateRangeLargePageAndCutToBothCollections() throws Exception {
        var page = BigInteger.valueOf(Integer.MAX_VALUE).add(ONE);
        when(access.check(CHASSIS, TOKEN)).thenReturn(ALLOWED);
        when(reads.list(CHASSIS, FROM, TO, page, 100, CUT))
                .thenReturn(new SessionPage(CUT, page, 100, 3, List.of()));
        when(reads.history(CHASSIS, ID, RPM, FROM, TO, page, 100, CUT))
                .thenReturn(new HistoryPage(CUT, page, 100, 3, List.of()));
        for (var query : List.of(request(PATH), history())) {
            success(query.param("from", FROM.toString()).param("to", TO.toString())
                    .param("page", page.toString()).param("size", "100").param("asOf", CUT.toString()))
                    .andExpect(jsonPath("$.page").value(page.longValueExact()))
                    .andExpect(jsonPath("$.size").value(100))
                    .andExpect(jsonPath("$.total").value(3))
                    .andExpect(jsonPath("$.items").isEmpty());
        }
    }

    @Test
    void distinguishesNoVisibleSessionFromPartialDetailAndEmptyMeasurements() throws Exception {
        when(access.check(CHASSIS, TOKEN)).thenReturn(ALLOWED);
        when(reads.latest(CHASSIS, null)).thenReturn(new Detail(CUT, null));
        when(reads.detail(CHASSIS, ID, CUT)).thenReturn(new Detail(CUT,
                new Summary(ID, State.FINISHED, null, TO, null)));
        when(reads.measurements(CHASSIS, ID, CUT)).thenReturn(new MeasurementReads.Latest(CUT, List.of()));

        success(request(LATEST)).andExpect(jsonPath("$.session").value(nullValue()));
        success(request(PATH + "/" + ID.toUpperCase(java.util.Locale.ROOT)).param("asOf", CUT.toString()))
                .andExpect(jsonPath("$.session.startedAt").value(nullValue()))
                .andExpect(jsonPath("$.session.durationSeconds").value(nullValue()))
                .andExpect(jsonPath("$.session.endedAt").value(TO.toString()))
                .andExpect(jsonPath("$.session.workSessionId").value(ID));
        success(request(READINGS).param("asOf", CUT.toString())).andExpect(jsonPath("$.items").isEmpty());
    }

    @Test
    void readsWholeCycleByIdentityAndChecksPermissionAgainForHistory() throws Exception {
        var item = new MeasurementReads.Measurement("record", RPM, BigDecimal.ZERO, "rpm",
                DataRecord.Quality.VALID, FROM, TO, new MeasurementReads.HistoricalContext("source", "version"));
        when(access.check(CHASSIS, TOKEN)).thenReturn(ALLOWED, SESSION_REQUIRED);
        when(reads.history(CHASSIS, ID, RPM, null, null, ONE, 20, null))
                .thenReturn(new HistoryPage(CUT, ONE, 20, 1, List.of(item)));
        success(history()).andExpect(jsonPath("$.items[0].value").value(0))
                .andExpect(jsonPath("$.items[0].quality").value("VALID"))
                .andExpect(jsonPath("$.items[0].context.sourceId").value("source"));
        problem(history().param("page", "2").param("asOf", CUT.toString()), 401, "SESSION_REQUIRED")
                .andExpect(header().string(HttpHeaders.WWW_AUTHENTICATE, "Session realm=\"PFC\""));
        var ordered = inOrder(access, reads);
        ordered.verify(access).check(CHASSIS, TOKEN);
        ordered.verify(reads).history(CHASSIS, ID, RPM, null, null, ONE, 20, null);
        ordered.verify(access).check(CHASSIS, TOKEN);
        ordered.verifyNoMoreInteractions();
    }

    @Test
    void rejectsInvalidQueriesBeforeReading() throws Exception {
        when(access.check(CHASSIS, TOKEN)).thenReturn(ALLOWED);
        for (var query : List.of(request(PATH + "/1-1-1-1-1"), request(PATH + "/bad/measurements/latest"),
                request(HISTORY), request(HISTORY).param("definitionId", "unknown"), history().param("definitionId", RPM),
                request(PATH).param("from", FROM.toString()), history().param("to", TO.toString()),
                history().param("from", FROM.toString()).param("to", FROM.toString()),
                request(PATH).param("from", TO.toString()).param("to", FROM.toString()),
                history().param("from", FROM.toString(), FROM.toString()).param("to", TO.toString()),
                request(PATH).param("from", FROM.toString()).param("to", TO.toString(), TO.toString()),
                request(PATH).param("page", "1", "2"), history().param("size", "20", "20"),
                request(PATH).param("page", "0"), history().param("page", "-1"), history().param("size", "1.0"),
                history().param("size", "0"), request(PATH).param("size", "101"), history().param("size", "4294967297"),
                request(DETAIL).param("asOf", "2026-02-30T12:00:00Z"),
                request(LATEST).param("asOf", "2026-01-15T12:00:00+00:00"),
                request(READINGS).param("asOf", ""), request(LATEST).param("asOf", CUT.toString(), CUT.toString()))) {
            problem(query, 400, "INVALID_REQUEST");
        }
        verifyNoInteractions(reads);
    }

    @Test
    void authorizesBeforeValidatingOrResolvingSessions() throws Exception {
        for (var path : List.of(PATH, LATEST, DETAIL, READINGS, HISTORY)) {
            problem(get(path), 401, "SESSION_REQUIRED");
        }
        problem(request(PATH).cookie(new Cookie("PFC_SESSION", TOKEN)), 401, "SESSION_REQUIRED");
        verifyNoInteractions(access, reads);
        when(access.check(CHASSIS, TOKEN)).thenReturn(UNAVAILABLE, ACCESS_DENIED);
        problem(request(READINGS), 500, "SERVER_ERROR");
        for (var path : List.of(PATH, LATEST, DETAIL, READINGS, HISTORY, PATH + "/invalid")) {
            problem(request(path), 403, "ACCESS_DENIED");
        }
        verifyNoInteractions(reads);
    }

    @Test
    void usesSameMissingSessionProblemOnAllIdentityRoutes() throws Exception {
        when(access.check(CHASSIS, TOKEN)).thenReturn(ALLOWED);
        when(reads.detail(CHASSIS, ID, null)).thenThrow(new WorkSessionReads.NotFound());
        when(reads.measurements(CHASSIS, ID, null)).thenThrow(new WorkSessionReads.NotFound());
        when(reads.history(CHASSIS, ID, RPM, null, null, ONE, 20, null)).thenThrow(new WorkSessionReads.NotFound());
        for (var query : List.of(request(DETAIL), request(READINGS), history())) {
            problem(query, 404, "WORK_SESSION_NOT_FOUND");
        }
    }

    @Test
    void distinguishesRejectedQueriesAndCutsFromStorageFailure() throws Exception {
        when(access.check(CHASSIS, TOKEN)).thenReturn(ALLOWED);
        when(reads.latest(CHASSIS, CUT)).thenThrow(new MeasurementReads.InvalidVisibilityCut(),
                new IllegalArgumentException("private storage details"));
        when(reads.list(CHASSIS, null, null, ONE, 20, null)).thenThrow(new WorkSessionReads.InvalidQuery());
        problem(request(PATH), 400, "INVALID_REQUEST");
        problem(request(LATEST).param("asOf", CUT.toString()), 400, "INVALID_REQUEST");
        problem(request(LATEST).param("asOf", CUT.toString()), 500, "SERVER_ERROR");
    }
}
