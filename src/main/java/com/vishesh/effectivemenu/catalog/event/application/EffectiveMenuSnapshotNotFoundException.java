package com.vishesh.effectivemenu.catalog.event.application;

/** Signals that an event references an outlet without a stored snapshot. */
public class EffectiveMenuSnapshotNotFoundException extends RuntimeException {

	public EffectiveMenuSnapshotNotFoundException(String message) {
		super(message);
	}

	public EffectiveMenuSnapshotNotFoundException(Long outletId) {
		this("Effective menu snapshot is not available for outlet " + outletId);
	}

}
