// SPDX-License-Identifier: GPL-3.0-only
package rcbridge

import (
	"context"
	"testing"

	"github.com/rclone/rclone/fs"
	"github.com/rclone/rclone/fs/cache"
	"github.com/rclone/rclone/fs/config"
	"github.com/rclone/rclone/fstest/mockfs"
	"github.com/rclone/rclone/fstest/mockobject"
	"github.com/stretchr/testify/require"
)

type readerReservation struct {
	fs.Object
}

func (o readerReservation) IsParkedReservation(name string) bool { return o.Remote() == name }

func TestReaderListingSkipsOnlyVerifiedEmptyReservations(t *testing.T) {
	storageTestConfig(t)
	const remote = "ReaderFixture"
	config.Data().SetValue(remote, "type", "drive")
	require.NoError(t, config.Data().Save())

	backend, err := mockfs.NewFs(context.Background(), remote, "", nil)
	require.NoError(t, err)
	files := backend.(*mockfs.Fs)
	const parked = ".rsaf-empty-original-id"
	const lookalike = ".rsaf-empty-unmarked"
	const edited = ".rsaf-empty-edited"
	files.AddObject(mockobject.New("001.jpg").WithContent([]byte("page bytes"), mockobject.SeekModeNone))
	files.AddObject(readerReservation{mockobject.New(parked).WithContent(nil, mockobject.SeekModeNone)})
	files.AddObject(mockobject.New(lookalike).WithContent(nil, mockobject.SeekModeNone))
	// Keep local or external content visible even if an earlier listing marked its empty base.
	files.AddObject(readerReservation{mockobject.New(edited).WithContent([]byte("independent edit"), mockobject.SeekModeNone)})

	for i := 0; i < 2; i++ {
		cache.Put(remote+":", backend)
		var fault RbError
		entries := RbDocListDir(remote+":", &fault)
		require.NotNil(t, entries, "%v", fault)
		var names []string
		for i := 0; i < entries.Size(); i++ {
			names = append(names, entries.Get(i).Name)
		}
		require.ElementsMatch(t, []string{"001.jpg", lookalike, edited}, names)
		// The filter applies to SAF children only. Raw recovery and explicit lookup retain the item.
		require.NotNil(t, RbDocStat(remote+":"+parked, &fault), "%v", fault)
		clearInstances(false)
	}
}
