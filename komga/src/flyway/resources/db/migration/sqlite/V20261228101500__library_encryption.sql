ALTER TABLE LIBRARY
    ADD COLUMN ENCRYPT_BOOKS boolean NOT NULL DEFAULT 0;

-- keys are kept when a library is deleted, as the encrypted books are still on disk
CREATE TABLE LIBRARY_KEY
(
    ID                 varchar  NOT NULL PRIMARY KEY,
    LIBRARY_ID         varchar  NOT NULL,
    CONTENT            varchar  NOT NULL,
    CREATED_DATE       datetime NOT NULL DEFAULT CURRENT_TIMESTAMP,
    LAST_MODIFIED_DATE datetime NOT NULL DEFAULT CURRENT_TIMESTAMP
);
