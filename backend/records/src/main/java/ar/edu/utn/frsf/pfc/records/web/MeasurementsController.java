package ar.edu.utn.frsf.pfc.records.web;

import java.time.DateTimeException;
import java.time.Instant;

import jakarta.servlet.http.HttpServletRequest;

import ar.edu.utn.frsf.pfc.records.station.WebMachineAccessClient;
import ar.edu.utn.frsf.pfc.records.storage.MeasurementReads;
import ar.edu.utn.frsf.pfc.records.storage.MeasurementReads.HistoryQuery;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

import static ar.edu.utn.frsf.pfc.records.web.MachineRequests.Problem;
import static ar.edu.utn.frsf.pfc.records.web.MachineRequests.number;
import static ar.edu.utn.frsf.pfc.records.web.MachineRequests.ok;
import static ar.edu.utn.frsf.pfc.records.web.MachineRequests.optionalUtc;
import static ar.edu.utn.frsf.pfc.records.web.MachineRequests.parameter;
import static ar.edu.utn.frsf.pfc.records.web.MachineRequests.utc;

@RestController
class MeasurementsController {

    private final MachineRequests requests;
    private final MeasurementReads measurements;

    MeasurementsController(WebMachineAccessClient access, MeasurementReads measurements) {
        this.requests = new MachineRequests(access);
        this.measurements = measurements;
    }

    @GetMapping("/api/v1/machines/{chassis}/measurements/latest")
    ResponseEntity<?> latest(@PathVariable String chassis, HttpServletRequest request) {
        return requests.authorized(chassis, request, () -> ok(measurements.latest(chassis)));
    }

    @GetMapping("/api/v1/machines/{chassis}/measurements/history")
    ResponseEntity<?> history(@PathVariable String chassis, HttpServletRequest request) {
        return requests.authorized(chassis, request, () -> readHistory(chassis, request));
    }

    private ResponseEntity<?> readHistory(String chassis, HttpServletRequest request) {
        HistoryQuery query;
        Instant asOf;
        try {
            query = new HistoryQuery(chassis, parameter(request, "definitionId", ""),
                    utc(parameter(request, "from", "")), utc(parameter(request, "to", "")),
                    number(parameter(request, "page", "1")), number(parameter(request, "size", "20")).intValueExact());
            asOf = optionalUtc(request, "asOf");
        } catch (IllegalArgumentException | DateTimeException | ArithmeticException invalid) {
            return Problem.INVALID_HISTORY_QUERY.response();
        }
        try {
            return ok(asOf == null ? measurements.history(query) : measurements.historyAt(query, asOf));
        } catch (MeasurementReads.InvalidVisibilityCut invalid) {
            return Problem.INVALID_HISTORY_QUERY.response();
        }
    }
}
