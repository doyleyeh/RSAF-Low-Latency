// SPDX-License-Identifier: GPL-3.0-only
package rcbridge

import "time"

// A healthy slot occupant can delay admission by more than the ordinary
// inactivity timeout. Bound that extra wait without capping an advancing source.
const renameInactivity = 30 * time.Second
const renameAdmissionLimit = 2 * time.Minute

type renameWaitTimer struct {
	previous                                              uploadProgress
	lastSourceProgress, lastBlockerRead, admissionStarted time.Time
}

func (w *renameWaitTimer) expired(now time.Time, p uploadProgress) bool {
	if p.Bytes != w.previous.Bytes || p.Jobs != w.previous.Jobs {
		w.lastSourceProgress = now
	}
	if p.Admitted.After(w.lastSourceProgress) {
		w.lastSourceProgress = p.Admitted
	}
	w.previous = p
	if !p.Waiting || p.Admitted.After(w.lastBlockerRead) {
		w.lastBlockerRead = time.Time{}
	}
	if p.Waiting && p.BlockerRead.After(w.lastBlockerRead) {
		w.lastBlockerRead = p.BlockerRead
	}
	if p.Waiting && w.admissionStarted.IsZero() {
		w.admissionStarted = now
	}
	if now.Sub(w.lastSourceProgress) < renameInactivity {
		return false
	}
	return !p.Waiting || now.Sub(w.admissionStarted) >= renameAdmissionLimit ||
		w.lastBlockerRead.IsZero() || now.Sub(w.lastBlockerRead) >= renameInactivity
}
