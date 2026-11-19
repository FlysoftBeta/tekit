'use strict';

/** Command line usage error; the entry point prints the usage text and exits with code 2. */
class UsageError extends Error {
    constructor(message, usage) {
        super(message);
        this.name = 'UsageError';
        this.usage = usage;
    }
}

module.exports = { UsageError };
