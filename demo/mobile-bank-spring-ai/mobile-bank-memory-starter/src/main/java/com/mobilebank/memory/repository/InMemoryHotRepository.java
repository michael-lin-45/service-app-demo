package com.mobilebank.memory.repository;

import com.mobilebank.memory.config.StorageType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class InMemoryHotRepository extends AbstractInMemoryRepository {

    private static final Logger log = LoggerFactory.getLogger(InMemoryHotRepository.class);

    public InMemoryHotRepository() { this(100); }

    public InMemoryHotRepository(int maxCapacity) {
        super(maxCapacity);
        log.info("[InMemoryHotRepository] initialized with maxCapacity={}", maxCapacity);
    }

    @Override
    public String getStorageType() { return StorageType.IN_MEMORY.getCode(); }
}
