/**
 * JDK {@link java.net.http.HttpClient} WebSocket connector implementing the DEV-C01 Wire v1
 * device transport on Java 25 with internal Jackson Core 3.3.0 streaming codecs.
 *
 * <p>Hosts construct a {@link DeviceConnector} by injecting their own no-redirect
 * {@link java.net.http.HttpClient}, {@link CredentialProvider}, device authorities, durable
 * dispatch journal, receipt replay store, executors and UTC clock. Each connector registers a
 * single frozen {@link io.github.izuloom.korda.device.Services} table before connecting to a
 * configured WSS {@link Profile}, enforces bounded queues and strict UTF-8 / JSON limits, and
 * emits sanitized {@link ConnectionEvent} transitions without leaking credentials or peer text.
 *
 * <h2>Getting started</h2>
 * Add {@code io.github.izuloom.korda:device-client-jdk} to the application and use Java 25 or
 * later. Register a typed service on {@link io.github.izuloom.korda.device.Services}, configure
 * a {@link Profile} pointing to a trusted WSS endpoint, connect via {@link DeviceConnector}, and
 * drain cleanly on shutdown.
 *
 * <p>Save the following file as {@code consumer/DeviceClientJdkConsumer.java} under the
 * application's Java source root and run {@code consumer.DeviceClientJdkConsumer.main}.
 *
 * {@snippet file="consumer/DeviceClientJdkConsumer.java"}
 */
package io.github.izuloom.korda.device.jdk;
