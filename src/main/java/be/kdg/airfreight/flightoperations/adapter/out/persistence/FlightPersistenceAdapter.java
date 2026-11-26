package be.kdg.airfreight.flightoperations.adapter.out.persistence;

import be.kdg.airfreight.flightoperations.domain.entity.Delay;
import be.kdg.airfreight.flightoperations.domain.aggregate.Flight;

import be.kdg.airfreight.common.*;
import be.kdg.airfreight.flightoperations.domain.enums.DelayPhase;
import be.kdg.airfreight.flightoperations.adapter.out.persistence.entity.DelayJpaEntity;
import be.kdg.airfreight.flightoperations.adapter.out.persistence.entity.FlightJpaEntity;
import be.kdg.airfreight.flightoperations.adapter.out.persistence.repository.DelayJpaRepository;
import be.kdg.airfreight.flightoperations.adapter.out.persistence.repository.FlightJpaRepository;
import be.kdg.airfreight.flightoperations.port.in.usecase.FlightSelection;
import be.kdg.airfreight.flightoperations.port.out.*;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.time.LocalDate;
import java.util.*;

@Component
@Order(1)
class FlightPersistenceAdapter implements FlightLoadPort, FlightUpdatePort {
    private final FlightJpaRepository repository;
    private final DelayJpaRepository delays;
    private final FlightDelayHistory history;
    private final EntityManager entityManager;

    FlightPersistenceAdapter(FlightJpaRepository repository, DelayJpaRepository delays,
                             FlightDelayHistory history, EntityManager entityManager) {
        this.repository = repository;
        this.delays = delays;
        this.history = history;
        this.entityManager = entityManager;
    }

    public Optional<Flight> load(FlightId id) { return repository.findById(id.key()).map(history::restore); }
    public List<Flight> findFlights(FlightSelection selection) {
        return repository.findFlights(selection.date(),
                selection.number() == null ? null : selection.number().value(),
                selection.departureAirport() == null ? null : selection.departureAirport().value(),
                selection.arrivalAirport() == null ? null : selection.arrivalAirport().value(),
                selection.status() == null ? null : selection.status().name())
                .stream().map(history::restore).toList();
    }
    public List<Flight> loadExpired(LocalDate date) {
        return repository.findByScheduledDepartureDateLessThanEqual(date).stream().map(history::restore).toList();
    }
    public void update(Flight flight) {
        FlightJpaEntity entity = repository.findById(flight.getId().key()).orElseGet(FlightJpaEntity::new);
        FlightDelayHistory.Changes changes = history.prepare(flight, entity);
        saveCurrentState(entity, flight);
        if (changes.hasEvents()) {
            // Child-only delay edits must conflict with concurrent departure or arrival changes too.
            entityManager.lock(entity, LockModeType.OPTIMISTIC_FORCE_INCREMENT);
        }
        history.append(flight, changes);
    }

    private void saveCurrentState(FlightJpaEntity entity, Flight flight) {
        List<DelayJpaEntity> previousDelays = new ArrayList<>(entity.getDelays());
        updateEntity(entity, flight);
        delays.saveAll(entity.getDelays());
        for (DelayJpaEntity previous : previousDelays) {
            if (!entity.getDelays().contains(previous)) delays.delete(previous);
        }
        repository.saveAndFlush(entity);
    }

    public void remove(Flight flight) {
        repository.findById(flight.getId().key()).ifPresent(entity -> {
            history.remove(flight.getId().key());
            delays.deleteAll(entity.getDelays());
            repository.delete(entity);
        });
    }

    private void updateEntity(FlightJpaEntity entity, Flight flight) {
        entity.setId(flight.getId().key());
        entity.setFlightNumber(flight.getId().flightNumber().value());
        entity.setScheduledDepartureDate(flight.getId().scheduledDepartureDate());
        entity.setDepartureAirport(flight.getId().departureAirport().value());
        entity.setArrivalAirport(flight.getArrivalAirport().value());
        entity.setAircraftRegistration(flight.getAircraftRegistration().value());
        entity.setScheduledDeparture(flight.getScheduledDeparture());
        entity.setScheduledArrival(flight.getScheduledArrival());
        entity.setActualDeparture(flight.getActualDeparture());
        entity.setActualArrival(flight.getActualArrival());
        entity.setFinalLoadReceived(flight.isFinalLoadReceived());

        List<DelayJpaEntity> previousDelays = entity.getDelays();
        List<DelayJpaEntity> updatedDelays = new ArrayList<>();
        for (Delay delay : flight.getDepartureDelays()) {
            updatedDelays.add(toEntity(delay, DelayPhase.DEPARTURE, previousDelays));
        }
        for (Delay delay : flight.getArrivalDelays()) {
            updatedDelays.add(toEntity(delay, DelayPhase.ARRIVAL, previousDelays));
        }
        entity.setDelays(updatedDelays);
    }

    private DelayJpaEntity toEntity(Delay delay, DelayPhase phase, List<DelayJpaEntity> previousDelays) {
        DelayJpaEntity entity = previousDelays.stream()
                .filter(previous -> previous.getDelayId().equals(delay.id().value()))
                .findFirst().orElseGet(DelayJpaEntity::new);
        entity.setDelayId(delay.id().value());
        entity.setCode(delay.code().value());
        entity.setDescription(delay.description());
        entity.setMinutes(delay.minutes());
        entity.setPhase(phase);
        return entity;
    }

}
