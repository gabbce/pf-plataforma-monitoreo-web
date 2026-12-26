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
import ar.edu.utn.frsf.pfc.records.storage.MeasurementReads.HistoryQuery;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import static ar.edu.utn.frsf.pfc.records.station.WebMachineAccessClient.Decision.ACCESS_DENIED;
import static ar.edu.utn.frsf.pfc.records.station.WebMachineAccessClient.Decision.ALLOWED;
import static ar.edu.utn.frsf.pfc.records.station.WebMachineAccessClient.Decision.SESSION_REQUIRED;
import static ar.edu.utn.frsf.pfc.records.station.WebMachineAccessClient.Decision.UNAVAILABLE;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(controllers = MeasurementsController.class)
class MeasurementsControllerTests {

    private static final String CHASSIS = "000123";
    private static final String PATH = "/api/v1/machines/" + CHASSIS + "/measurements/latest";
    private static final String TOKEN = "a".repeat(43);
    private static final String COOKIE_NAME = "PFC_SESSION";
    private static final String HISTORY = "/api/v1/machines/" + CHASSIS + "/measurements/history";
    private static final Instant FROM = Instant.parse("2026-01-15T12:00:00.123456789Z");
    private static final Instant TO = FROM.plusSeconds(3600);
    private static final Instant CUT = Instant.parse("2026-01-16T12:00:00.123456Z");

    @Autowired
    private MockMvc mvc;

    @MockitoBean
    private WebMachineAccessClient access;

    @MockitoBean
    private MeasurementReads reads;

    private static MockHttpServletRequestBuilder history() {
        return get(HISTORY).cookie(new Cookie(COOKIE_NAME, TOKEN)).param("definitionId", "engine.rpm")
                .param("from", FROM.toString()).param("to", TO.toString());
    }

    @Test
    void returnsAuthorizedHistoryWithDefaultsAndOriginalContext() throws Exception {
        var query = new HistoryQuery(CHASSIS, "engine.rpm", FROM, TO, 1, 20);
        var item = new MeasurementReads.Measurement("id", "engine.rpm", BigDecimal.ZERO, "rpm",
                DataRecord.Quality.VALID, FROM, TO, new MeasurementReads.HistoricalContext("source", "version"));
        when(access.check(CHASSIS, TOKEN)).thenReturn(ALLOWED);
        when(reads.history(query)).thenReturn(new HistoryPage(CUT, query.page(), 20, 1, List.of(item)));
        mvc.perform(history()).andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.asOf").value(CUT.toString()))
                .andExpect(jsonPath("$.page").value(1)).andExpect(jsonPath("$.size").value(20))
                .andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.items[0].occurredAt").value(FROM.toString()))
                .andExpect(jsonPath("$.items[0].receivedAt").value(TO.toString()))
                .andExpect(jsonPath("$.items[0].value").value(0))
                .andExpect(jsonPath("$.items[0].context.sourceId").value("source"))
                .andExpect(jsonPath("$.items[0].context.appliedConfigVersion").value("version"));
        var ordered = inOrder(access, reads);
        ordered.verify(access).check(CHASSIS, TOKEN);
        ordered.verify(reads).history(query);
    }

    @Test
    void returnsAnEmptyPageForAnAuthorizedIntervalWithoutData() throws Exception {
        var query = new HistoryQuery(CHASSIS, "engine.rpm", FROM, TO, 1, 20);
        when(access.check(CHASSIS, TOKEN)).thenReturn(ALLOWED);
        when(reads.historyAt(query, CUT)).thenReturn(new HistoryPage(CUT, query.page(), 20, 0, List.of()));
        mvc.perform(history().param("asOf", CUT.toString())).andExpect(status().isOk())
                .andExpect(jsonPath("$.asOf").value(CUT.toString()))
                .andExpect(jsonPath("$.total").value(0)).andExpect(jsonPath("$.items").isEmpty());
    }

    @Test
    void preservesLargePageAndCutAndChecksAccessAgainBeforeReading() throws Exception {
        var page = BigInteger.valueOf(Integer.MAX_VALUE).add(BigInteger.ONE);
        var query = new HistoryQuery(CHASSIS, "engine.rpm", FROM, TO, page, 100);
        when(access.check(CHASSIS, TOKEN)).thenReturn(ALLOWED, ACCESS_DENIED);
        when(reads.historyAt(query, CUT)).thenReturn(new HistoryPage(CUT, page, 100, 60, List.of()));
        mvc.perform(history().param("page", page.toString()).param("size", "100").param("asOf", CUT.toString()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items").isEmpty())
                .andExpect(jsonPath("$.page").value(page.longValueExact())).andExpect(jsonPath("$.total").value(60));
        mvc.perform(history().param("page", "2").param("asOf", CUT.toString()))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("ACCESS_DENIED"))
                .andExpect(jsonPath("$.items").doesNotExist()).andExpect(jsonPath("$.total").doesNotExist());
        var ordered = inOrder(access, reads);
        ordered.verify(access).check(CHASSIS, TOKEN);
        ordered.verify(reads).historyAt(query, CUT);
        ordered.verify(access).check(CHASSIS, TOKEN);
        ordered.verifyNoMoreInteractions();
    }

    @Test
    void rejectsInvalidHistoryQueriesBeforeReading() throws Exception {
        when(access.check(CHASSIS, TOKEN)).thenReturn(ALLOWED);
        for (var request : List.of(get(HISTORY).cookie(new Cookie(COOKIE_NAME, TOKEN)),
                history().param("definitionId", "engine.rpm"), history().param("from", FROM.toString()),
                history().param("to", TO.toString()), history().param("page", "1", "2"),
                history().param("size", "1", "1"), history().param("asOf", CUT.toString(), CUT.toString()),
                history().param("page", "0"), history().param("page", "-1"), history().param("page", "1.0"),
                history().param("size", ""), history().param("size", "0"), history().param("size", "101"),
                history().param("size", "4294967297"), history().param("asOf", ""),
                history().param("asOf", "2026-01-15T12:00:00+00:00"), history().param("asOf", "2026-01-15t12:00:00z"),
                history().param("asOf", "2026-02-30T12:00:00Z"), history().param("asOf", "2026-01-15T24:00:00Z"),
                get(HISTORY).cookie(new Cookie(COOKIE_NAME, TOKEN)).param("definitionId", "unknown")
                        .param("from", FROM.toString()).param("to", TO.toString()),
                get(HISTORY).cookie(new Cookie(COOKIE_NAME, TOKEN)).param("definitionId", "engine.rpm")
                        .param("from", FROM.toString()).param("to", FROM.toString()))) {
            mvc.perform(request).andExpect(status().isBadRequest())
                    .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                    .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                    .andExpect(jsonPath("$.code").value("INVALID_HISTORY_QUERY"))
                    .andExpect(jsonPath("$.status").value(400));
        }
        verifyNoInteractions(reads);
    }

    @Test
    void distinguishesRejectedCutFromInternalFailure() throws Exception {
        var query = new HistoryQuery(CHASSIS, "engine.rpm", FROM, TO, 1, 20);
        when(access.check(CHASSIS, TOKEN)).thenReturn(ALLOWED);
        when(reads.historyAt(query, CUT)).thenThrow(new MeasurementReads.InvalidVisibilityCut(),
                new IllegalArgumentException("private storage details"));
        mvc.perform(history().param("asOf", CUT.toString())).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_HISTORY_QUERY"));
        mvc.perform(history().param("asOf", CUT.toString())).andExpect(status().isInternalServerError())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(jsonPath("$.code").value("SERVER_ERROR")).andExpect(jsonPath("$.detail").doesNotExist());
    }

    @Test
    void neverReadsHistoryWithoutAValidSessionAndPermission() throws Exception {
        mvc.perform(get(HISTORY)).andExpect(status().isUnauthorized());
        mvc.perform(history().cookie(new Cookie(COOKIE_NAME, TOKEN))).andExpect(status().isUnauthorized());
        verifyNoInteractions(access, reads);
        when(access.check(CHASSIS, TOKEN)).thenReturn(SESSION_REQUIRED, ACCESS_DENIED, UNAVAILABLE);
        mvc.perform(history()).andExpect(status().isUnauthorized())
                .andExpect(header().string(HttpHeaders.WWW_AUTHENTICATE, "Session realm=\"PFC\""))
                .andExpect(jsonPath("$.code").value("SESSION_REQUIRED"));
        mvc.perform(history()).andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("ACCESS_DENIED"));
        mvc.perform(history()).andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.code").value("SERVER_ERROR"));
        verifyNoInteractions(reads);
    }

    @Test
    void onlyReadsAfterAuthorizationAndKeepsTheTextualChassis() throws Exception {
        var asOf = Instant.parse("2026-01-15T12:05:00.702321Z");
        when(access.check(CHASSIS, TOKEN)).thenReturn(ALLOWED);
        when(reads.latest(CHASSIS)).thenReturn(new MeasurementReads.Latest(asOf, List.of()));

        mvc.perform(get(PATH).cookie(new Cookie(COOKIE_NAME, TOKEN)))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.asOf").value(asOf.toString()))
                .andExpect(jsonPath("$.items").isEmpty());

        var ordered = inOrder(access, reads);
        ordered.verify(access).check(CHASSIS, TOKEN);
        ordered.verify(reads).latest(CHASSIS);
    }

    @Test
    void failsClosedForMissingMalformedOrDuplicateCookiesBeforeContactingManagement() throws Exception {
        for (var cookies : List.of(new Cookie[] {new Cookie("other", TOKEN)},
                new Cookie[] {new Cookie(COOKIE_NAME, "invalid")},
                new Cookie[] {new Cookie(COOKIE_NAME, TOKEN), new Cookie(COOKIE_NAME, TOKEN)})) {
            mvc.perform(get(PATH).cookie(cookies))
                    .andExpect(status().isUnauthorized())
                    .andExpect(header().string(HttpHeaders.WWW_AUTHENTICATE, "Session realm=\"PFC\""))
                    .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                    .andExpect(jsonPath("$.code").value("SESSION_REQUIRED"));
        }
        mvc.perform(get(PATH))
                .andExpect(status().isUnauthorized());
        verifyNoInteractions(access, reads);
    }

    @Test
    void distinguishesSessionDenialAndUnavailableManagementWithoutReadingMeasurements() throws Exception {
        when(access.check(CHASSIS, TOKEN)).thenReturn(SESSION_REQUIRED, ACCESS_DENIED, UNAVAILABLE);

        mvc.perform(get(PATH).cookie(new Cookie(COOKIE_NAME, TOKEN)))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string(HttpHeaders.WWW_AUTHENTICATE, "Session realm=\"PFC\""))
                .andExpect(jsonPath("$.code").value("SESSION_REQUIRED"));
        mvc.perform(get(PATH).cookie(new Cookie(COOKIE_NAME, TOKEN)))
                .andExpect(status().isForbidden())
                .andExpect(header().doesNotExist(HttpHeaders.WWW_AUTHENTICATE))
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("ACCESS_DENIED"));
        mvc.perform(get(PATH).cookie(new Cookie(COOKIE_NAME, TOKEN)))
                .andExpect(status().isInternalServerError())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(header().doesNotExist(HttpHeaders.WWW_AUTHENTICATE))
                .andExpect(jsonPath("$.code").value("SERVER_ERROR"));

        verifyNoInteractions(reads);
    }

    @Test
    void returnsContractErrorWhenStorageFailsWithoutLeakingTheCause() throws Exception {
        when(access.check(CHASSIS, TOKEN)).thenReturn(ALLOWED);
        when(reads.latest(CHASSIS)).thenThrow(new IllegalStateException("internal database detail"));

        mvc.perform(get(PATH).cookie(new Cookie(COOKIE_NAME, TOKEN)))
                .andExpect(status().isInternalServerError())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.type").value("about:blank"))
                .andExpect(jsonPath("$.status").value(500))
                .andExpect(jsonPath("$.code").value("SERVER_ERROR"))
                .andExpect(jsonPath("$.detail").doesNotExist());
    }
}
