package com.mobilebank.memory.repository;

import com.mobilebank.memory.config.StorageType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class InMemoryColdRepository extends AbstractInMemoryRepository {

    private static final Logger log = LoggerFactory.getLogger(InMemoryColdRepository.class);

    public InMemoryColdRepository() {
        super(Integer.MAX_VALUE);
        log.info("[InMemoryColdRepository] initialized");
    }

    @Override
    public String getStorageType() { return StorageType.IN_MEMORY.getCode(); }
}
