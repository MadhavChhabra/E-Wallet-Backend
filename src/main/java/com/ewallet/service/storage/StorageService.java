package com.ewallet.service.storage;

import org.springframework.core.io.Resource;
import org.springframework.web.multipart.MultipartFile;

/** Where photos are kept, on disk or in S3 (app.storage.type). */
public interface StorageService {

    /** Validates and stores the file, returning the generated opaque filename. */
    String store(MultipartFile file);

    /** Loads a previously stored file by its opaque filename. */
    Resource load(String filename);

    /** Removes a stored file. Does nothing if it is already gone. */
    void delete(String filename);
}
