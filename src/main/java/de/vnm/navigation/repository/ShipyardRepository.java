package de.vnm.navigation.repository;

import org.springframework.stereotype.Repository;

@Repository
public class ShipyardRepository extends LocationDataRepository {
    public ShipyardRepository(Store store) {
        super(store, Store.SHIPYARDS);
    }
}
