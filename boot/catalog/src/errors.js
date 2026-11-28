'use strict';

/** An error rendered to the client as `{"error": code, "message": message}`. */
class AppError extends Error {
    constructor(status, code, message) {
        super(message);
        this.name = 'AppError';
        this.status = status;
        this.code = code;
    }
}

const badRequest = (message) => new AppError(400, 'BAD_REQUEST', message);

const notFound = (message) => new AppError(404, 'NOT_FOUND', message);

module.exports = { AppError, badRequest, notFound };
