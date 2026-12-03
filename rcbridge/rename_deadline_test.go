// SPDX-License-Identifier: GPL-3.0-only
package rcbridge

import (
	"testing"
	"time"

	"github.com/stretchr/testify/require"
)

func TestRenameAdmissionDeadline(t *testing.T) {
	start := time.Now()
	tick := func(seconds int) time.Time { return start.Add(time.Duration(seconds) * time.Second) }
	var timer renameWaitTimer
	p := uploadProgress{Jobs: 1, Waiting: true}
	require.False(t, timer.expired(tick(0), p))
	p.BlockerRead = tick(33)
	require.False(t, timer.expired(tick(34), p), "a healthy occupied slot can exceed the source inactivity deadline")
	p.BlockerRead = time.Time{}
	require.False(t, timer.expired(tick(35), p), "the next slot holder has not read a byte yet")
	require.True(t, timer.expired(tick(64), p), "a stopped blocker grants no further time")
	p.BlockerRead = tick(120)
	require.True(t, timer.expired(tick(121), p), "a healthy blocker has a finite admission allowance")
	p.Waiting = false
	require.True(t, timer.expired(tick(121), p), "leaving a scheduler queue does not prove source admission")
	p.Admitted = tick(122)
	require.False(t, timer.expired(tick(122), p), "an admitted transfer has its own inactivity window")
	for s := 145; s <= 245; s += 20 {
		p.Bytes++
		require.False(t, timer.expired(tick(s), p))
	}
	p.BlockerRead = tick(280)
	require.True(t, timer.expired(tick(280), p), "unrelated progress must not extend an admitted source")
}
