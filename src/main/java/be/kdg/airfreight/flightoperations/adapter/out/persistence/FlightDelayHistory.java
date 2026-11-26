package be.kdg.airfreight.flightoperations.adapter.out.persistence;

import be.kdg.airfreight.flightoperations.domain.entity.Arrival;
import be.kdg.airfreight.flightoperations.domain.entity.Delay;
import be.kdg.airfreight.flightoperations.domain.entity.Departure;
import be.kdg.airfreight.flightoperations.domain.aggregate.Flight;
import be.kdg.airfreight.flightoperations.domain.vo.DelayCode;
import be.kdg.airfreight.flightoperations.domain.vo.DelayId;

import be.kdg.airfreight.common.*;
import be.kdg.airfreight.flightoperations.domain.enums.DelayPhase;
import be.kdg.airfreight.common.events.DelayEvent;
import be.kdg.airfreight.flightoperations.adapter.out.persistence.entity.DelayJpaEntity;
import be.kdg.airfreight.flightoperations.adapter.out.persistence.entity.DelayEventJpaEntity;
import be.kdg.airfreight.flightoperations.adapter.out.persistence.entity.DelaySnapshotJpaEntity;
import be.kdg.airfreight.flightoperations.adapter.out.persistence.entity.FlightJpaEntity;
import be.kdg.airfreight.flightoperations.adapter.out.persistence.repository.DelayEventJpaRepository;
import be.kdg.airfreight.flightoperations.adapter.out.persistence.repository.DelaySnapshotJpaRepository;
import org.springframework.stereotype.Component;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.json.JsonMapper;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.*;

@Component
class FlightDelayHistory {
    private static final Logger LOGGER = LoggerFactory.getLogger(FlightDelayHistory.class);
    private static final int SNAPSHOT_INTERVAL = 10;
    private final DelayEventJpaRepository delayEvents;
    private final DelaySnapshotJpaRepository delaySnapshots;
    private final JsonMapper mapper;

    FlightDelayHistory(DelayEventJpaRepository delayEvents, DelaySnapshotJpaRepository delaySnapshots, JsonMapper mapper) {
        this.delayEvents = delayEvents;
        this.delaySnapshots = delaySnapshots;
        this.mapper = mapper;
    }

    record Changes(Optional<DelaySnapshotJpaEntity> snapshot, long sequence,
                   List<Delay> baselineDeparture, List<Delay> baselineArrival, List<DelayEvent> pending) {
        boolean hasEvents() { return !pending.isEmpty(); }
    }

    Changes prepare(Flight flight, FlightJpaEntity storedFlight) {
        String flightKey = flight.getId().key();
        var snapshot = delaySnapshots.findFirstByFlightIdOrderBySequenceNumberDesc(flightKey);
        long sequence = delayEvents.findFirstByFlightIdOrderBySequenceNumberDesc(flightKey)
                .map(DelayEventJpaEntity::getSequenceNumber).orElse(0L);
        if (snapshot.isEmpty() && sequence != 0) {
            throw new IllegalStateException("Delay history has no baseline snapshot");
        }
        var pending = flight.getDomainEvents().stream().filter(DelayEvent.class::isInstance)
                .map(DelayEvent.class::cast).filter(event -> !delayEvents.existsById(event.eventUUID())).toList();
        return new Changes(snapshot, sequence, storedDelays(storedFlight, DelayPhase.DEPARTURE),
                storedDelays(storedFlight, DelayPhase.ARRIVAL), pending);
    }

    void append(Flight flight, Changes changes) {
        String flightKey = flight.getId().key();
        if (changes.snapshot().isEmpty()) {
            saveDelaySnapshot(flightKey, 0, changes.baselineDeparture(), changes.baselineArrival());
        }
        long sequence = changes.sequence();
        List<DelayEventJpaEntity> appended = new ArrayList<>();
        for (DelayEvent event : changes.pending()) {
            appended.add(new DelayEventJpaEntity(flightKey, ++sequence, event));
        }
        delayEvents.saveAll(appended);
        long checkpoint = changes.snapshot().map(DelaySnapshotJpaEntity::getSequenceNumber).orElse(0L);
        if (sequence - checkpoint >= SNAPSHOT_INTERVAL) {
            saveDelaySnapshot(flightKey, sequence, flight.getDepartureDelays(), flight.getArrivalDelays());
        }
    }

    void remove(String flightKey) {
        delayEvents.deleteByFlightId(flightKey);
        delaySnapshots.deleteByFlightId(flightKey);
    }

    Flight restore(FlightJpaEntity entity) {
        String flightKey = new FlightId(new FlightNumber(entity.getFlightNumber()), entity.getScheduledDepartureDate(),
                new Airport(entity.getDepartureAirport())).key();
        Optional<DelaySnapshotJpaEntity> snapshot = delaySnapshots.findFirstByFlightIdOrderBySequenceNumberDesc(flightKey);
        long checkpoint = snapshot.map(DelaySnapshotJpaEntity::getSequenceNumber).orElse(0L);
        List<DelayEventJpaEntity> tail = delayEvents
                .findByFlightIdAndSequenceNumberGreaterThanOrderBySequenceNumberAsc(flightKey, checkpoint);
        if (snapshot.isEmpty() && !tail.isEmpty()) {
            // The first history transaction may have committed between the two reads.
            snapshot = Optional.of(delaySnapshots.findFirstByFlightIdOrderBySequenceNumberDesc(flightKey)
                    .orElseThrow(() -> new IllegalStateException("Delay history has no baseline snapshot")));
            checkpoint = snapshot.get().getSequenceNumber();
            tail = delayEvents.findByFlightIdAndSequenceNumberGreaterThanOrderBySequenceNumberAsc(flightKey, checkpoint);
        }
        List<Delay> departureDelays = snapshot.map(row -> snapshotDelays(row.getDepartureDelays()))
                .orElseGet(() -> storedDelays(entity, DelayPhase.DEPARTURE));
        List<Delay> arrivalDelays = snapshot.map(row -> snapshotDelays(row.getArrivalDelays()))
                .orElseGet(() -> storedDelays(entity, DelayPhase.ARRIVAL));
        long expectedSequence = checkpoint;
        for (DelayEventJpaEntity event : tail) {
            if (event.getSequenceNumber() != ++expectedSequence) {
                throw new IllegalStateException("Incomplete delay history for " + flightKey);
            }
        }
        Departure departure = Departure.restore(entity.getScheduledDeparture(), entity.getActualDeparture(),
                departureDelays);
        Arrival arrival = Arrival.restore(entity.getScheduledArrival(), entity.getActualArrival(),
                arrivalDelays);
        LOGGER.debug("Restoring flight {} from delay snapshot {} and {} later events", flightKey, checkpoint, tail.size());
        return Flight.replayDelays(new FlightId(new FlightNumber(entity.getFlightNumber()), entity.getScheduledDepartureDate(),
                        new Airport(entity.getDepartureAirport())), new Airport(entity.getArrivalAirport()),
                new AircraftRegistration(entity.getAircraftRegistration()), departure, arrival, entity.isFinalLoadReceived(),
                tail.stream().map(this::toDomainEvent).toList());
    }

    private List<Delay> storedDelays(FlightJpaEntity entity, DelayPhase phase) {
        return entity.getDelays().stream().filter(delay -> delay.getPhase() == phase).map(this::toDomainDelay).toList();
    }

    private List<Delay> snapshotDelays(String json) {
        return Arrays.asList(mapper.readValue(json, Delay[].class));
    }

    private void saveDelaySnapshot(String flightKey, long sequence, List<Delay> departure, List<Delay> arrival) {
        delaySnapshots.save(new DelaySnapshotJpaEntity(UUID.randomUUID(), flightKey, sequence,
                LocalDateTime.now(ZoneOffset.UTC), mapper.writeValueAsString(departure), mapper.writeValueAsString(arrival)));
        LOGGER.info("Saved delay snapshot for flight {} through event {}", flightKey, sequence);
    }

    private DelayEvent toDomainEvent(DelayEventJpaEntity entity) {
        return new DelayEvent(entity.getEventId(), entity.getEventPit(), entity.getType().name(), entity.getPhase().name(),
                entity.getDelayId(), entity.getCode(), entity.getDescription(), entity.getMinutes());
    }

    private Delay toDomainDelay(DelayJpaEntity entity) {
        return new Delay(new DelayId(entity.getDelayId()), new DelayCode(entity.getCode()),
                entity.getDescription(), entity.getMinutes());
    }
}
