package com.ewallet.security;

import lombok.RequiredArgsConstructor;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Clears the cached user when the password changes, otherwise the old one keeps
 * working until the cache expires. Waits for the commit so it is not cached again.
 */
@Component
@RequiredArgsConstructor
public class UserDetailsCacheEvictor {

    static final String CACHE = "userDetails";

    private final CacheManager cacheManager;

    public void evictAfterCommit(String username) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    evict(username);
                }
            });
        } else {
            evict(username);
        }
    }

    private void evict(String username) {
        Cache cache = cacheManager.getCache(CACHE);
        if (cache != null && username != null) {
            cache.evict(username);
        }
    }
}
