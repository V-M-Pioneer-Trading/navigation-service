package de.vnm.navigation.repository;

import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/** {@code raw_json} is {@code {symbol, isComplete, materials}}; {@code fetched_at} is when the game was read. */
@Repository
public class ConstructionSiteRepository extends LocationDataRepository {
    public ConstructionSiteRepository(NamedParameterJdbcTemplate jdbc) {
        super(jdbc, "construction_sites");
    }
}
