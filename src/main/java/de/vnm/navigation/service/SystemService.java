package de.vnm.navigation.service;

import de.vnm.navigation.model.SystemSummary;
import de.vnm.navigation.repository.SystemRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * The known-systems list. A read of what this service already stores: it holds no client, takes
 * no session and never causes an upstream call, whoever asks (meta#201).
 */
@Service
public class SystemService {

    private final SystemRepository systems;

    public SystemService(SystemRepository systems) {
        this.systems = systems;
    }

    @Transactional(readOnly = true)   // two statements: one snapshot, so connections match the systems
    public List<SystemSummary> listKnown() {
        return systems.findAllKnown();
    }
}
