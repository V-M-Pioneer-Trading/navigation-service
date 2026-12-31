package de.vnm.navigation.repository;

import org.springframework.stereotype.Repository;

/** {@code rawJson} is {@code {symbol, isComplete, materials}}; {@code fetchedAt} is when the game was read. */
@Repository
public class ConstructionSiteRepository extends LocationDataRepository {
    public ConstructionSiteRepository(Store store) {
        super(store, Store.CONSTRUCTION_SITES);
    }
}
