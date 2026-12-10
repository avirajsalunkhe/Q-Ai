/**
 * Module {@code configuration}: cross-cutting Spring configuration (clock, scheduling, OpenAPI). Environment
 * specific values come from {@code application-*.yml} profiles and environment variables, never from code.
 *
 * <p>Rules: may depend on {@code common} only.
 */
package com.qai.configuration;
