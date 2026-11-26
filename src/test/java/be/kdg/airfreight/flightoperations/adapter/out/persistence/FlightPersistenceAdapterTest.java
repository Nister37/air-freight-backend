package be.kdg.airfreight.flightoperations.adapter.out.persistence;

import be.kdg.airfreight.common.*;
import be.kdg.airfreight.flightoperations.domain.aggregate.Flight;
import be.kdg.airfreight.flightoperations.domain.entity.Delay;
import be.kdg.airfreight.flightoperations.domain.vo.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.AfterEach;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
@ActiveProfiles("test")
class FlightPersistenceAdapterTest {
    @Autowired private FlightPersistenceAdapter adapter;
    @Autowired private TransactionTemplate transactions;
    @Autowired private JdbcTemplate jdbc;
    @MockitoBean(name = "rabbitTemplate") private RabbitTemplate rabbit;
    @MockitoBean(name = "mvtRabbitTemplate") private RabbitTemplate telegrams;

    @AfterEach
    void removeOnlyThisTestsFlights() {
        transactions.executeWithoutResult(status -> {
            for (String number : new String[]{"HJ701", "HJ702", "HJ703"}) adapter.remove(flight(number));
        });
    }

    @Test
    void restoresSnapshotAndLaterEventsWithoutPublishingOrDuplicatingThem() {
        Flight flight = flight("HJ701");
        transactions.executeWithoutResult(status -> adapter.update(flight));
        flight.clearDomainEvents();
        Delay delay = new Delay(DelayId.create(), new DelayCode("93"), "Rotation", 10);
        for (int change = 1; change <= 11; change++) {
            if (change == 1) flight.registerDepartureDelay(delay);
            else flight.correctDelay(delay.id(), 10 + change, "Change " + change);
            transactions.executeWithoutResult(status -> {
                adapter.update(flight);
                adapter.update(flight); // Re-saving the same pending events must not append them twice.
            });
            flight.clearDomainEvents();
        }
        Flight restored = transactions.execute(status -> adapter.load(flight.getId()).orElseThrow());
        assertNotNull(restored);
        assertEquals(21, restored.getDepartureDelays().getFirst().minutes());
        assertEquals("Change 11", restored.getDepartureDelays().getFirst().description());
        assertTrue(restored.getDomainEvents().isEmpty());
        String id = flight.getId().key();
        assertEquals(11, count("fo_delay_event", id));
        assertEquals(2, count("fo_delay_snapshot", id));
        assertEquals(10L, jdbc.queryForObject(
                "select max(sequence_number) from flightoperations.fo_delay_snapshot where flight_id = ?", Long.class, id));

        transactions.executeWithoutResult(status -> adapter.remove(restored));
        assertEquals(0, count("fo_delay_event", id));
        assertEquals(0, count("fo_delay_snapshot", id));
    }

    @Test
    void descriptionOnlyDelayChangeIncrementsFlightVersion() {
        Flight flight = flight("HJ702");
        transactions.executeWithoutResult(status -> adapter.update(flight));
        flight.clearDomainEvents();
        Delay delay = new Delay(DelayId.create(), new DelayCode("93"), "Rotation", 10);
        flight.registerDepartureDelay(delay);
        transactions.executeWithoutResult(status -> adapter.update(flight));
        flight.clearDomainEvents();
        Long before = version(flight);
        flight.correctDelay(delay.id(), 10, "Updated description only");
        transactions.executeWithoutResult(status -> adapter.update(flight));
        assertTrue(version(flight) > before);
    }

    @Test
    void refusesIncompleteReplayHistory() {
        Flight flight = flight("HJ703");
        transactions.executeWithoutResult(status -> adapter.update(flight));
        flight.clearDomainEvents();
        for (int i = 0; i < 2; i++) {
            flight.registerArrivalDelay(new Delay(DelayId.create(), new DelayCode("93"), "Rotation", 5));
            transactions.executeWithoutResult(status -> adapter.update(flight));
            flight.clearDomainEvents();
        }
        jdbc.update("delete from flightoperations.fo_delay_event where flight_id = ? and sequence_number = 1", flight.getId().key());
        assertThrows(IllegalStateException.class,
                () -> transactions.execute(status -> adapter.load(flight.getId())));
    }

    private int count(String table, String flightId) {
        return jdbc.queryForObject("select count(*) from flightoperations." + table + " where flight_id = ?", Integer.class, flightId);
    }

    private Long version(Flight flight) {
        return jdbc.queryForObject("select version from flightoperations.fo_flight where id = ?", Long.class, flight.getId().key());
    }

    private Flight flight(String number) {
        LocalDate date = LocalDate.of(2026, 12, 1);
        return Flight.announce(new FlightSchedule(date, date, Set.of(date.getDayOfWeek()),
                LocalTime.of(10, 0), LocalTime.of(12, 0), new FlightNumber(number),
                new Airport("BRU"), new Airport("ATH"), new AircraftRegistration("SXBAA")), date);
    }
}
