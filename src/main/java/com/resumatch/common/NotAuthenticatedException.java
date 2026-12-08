package com.resumatch.common;

/**
 * Nobody is logged in.
 *
 * <p>Distinct from {@link SecurityException}, which means "logged in, wrong
 * role" and maps to 403. Keeping the two apart lets a page show "log in again"
 * for one and "this page is for job seekers" for the other; before this class,
 * every unauthenticated call looked like a permission problem.</p>
 */
public class NotAuthenticatedException extends SecurityException {
    public NotAuthenticatedException(String message) {
        super(message);
    }
}
