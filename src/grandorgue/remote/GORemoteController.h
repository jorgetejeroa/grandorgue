/*
 * Copyright 2006 Milan Digital Audio LLC
 * Copyright 2009-2026 GrandOrgue contributors (see AUTHORS)
 * License GPL-2.0 or later
 * (https://www.gnu.org/licenses/old-licenses/gpl-2.0.html).
 */

#ifndef GOREMOTECONTROLLER_H
#define GOREMOTECONTROLLER_H

#include <map>
#include <string>
#include <vector>

#include <wx/string.h>

class GOMidiPlaylistDialog;
class GOOrganController;

/**
 * Executes the remote control commands and describes the state as JSON.
 * Called by GORemoteServer in the main thread.
 *
 * Commands (parameter a):
 * - state: nothing, only the state
 * - select (i), play (i, optional), playpause, stop, prev, next, fade,
 *   tempo (d), tempo100, seek (ms), auto (on=0/1), repeat (on=0/1),
 *   list (i, -1 = all pieces), refresh: the playlist
 * - vol (v): the volume in dB
 * - transpose (v): the transposition in semitones
 * - browse (p, optional): no command, describes the subfolders of a folder
 *   (default: the playlist folder) instead of the state
 * - setfolder (p): uses another folder for the playlist
 * - seqprev, seqnext, seqhome: the combination sequencer
 * - general (n = 1..50), bankprev, banknext, gc: the banked generals
 * - ogeneral (i): the generals defined by the organ
 * - organ (h): loads another installed organ, given by its hash
 */
class GORemoteController {
public:
  /** An installed organ that can be loaded */
  struct RemoteOrgan {
    wxString m_name;
    wxString m_hash;
    bool m_IsCurrent;
  };

  /** The services needed from the main window */
  class Host {
  public:
    virtual ~Host() {}

    /** @return the loaded organ or nullptr */
    virtual GOOrganController *GetOrganController() = 0;
    /** @return the playlist window, created hidden if necessary */
    virtual GOMidiPlaylistDialog &EnsureMidiPlaylist() = 0;
    /** @return the volume setting in dB */
    virtual int GetVolume() = 0;
    /** Sets the volume like the volume control of the main window */
    virtual void SetVolume(int volume) = 0;
    /** @return the transposition in semitones */
    virtual int GetTranspose() = 0;
    /** Sets the transposition like the control of the main window */
    virtual void SetTranspose(int semitones) = 0;
    /** @return the installed organs that can be loaded, recently used first */
    virtual std::vector<RemoteOrgan> GetRemoteOrgans() = 0;
    /**
     * Starts loading another organ. The loading happens later in the main
     * loop, so the request is answered at once
     * @param hash the hash of the organ
     */
    virtual void LoadOrganByHash(const wxString &hash) = 0;
    /** @return whether an organ is being loaded now */
    virtual bool IsOrganLoading() = 0;
  };

private:
  Host &r_host;

  void Execute(
    const std::string &action,
    const std::map<std::string, std::string> &params);
  std::string GetStateJson();
  std::string GetBrowseJson(const std::string &path);

public:
  GORemoteController(Host &host) : r_host(host) {}

  /**
   * Executes a command
   * @param action the command name
   * @param params the command parameters
   * @return the state after the command as JSON
   */
  std::string Handle(
    const std::string &action,
    const std::map<std::string, std::string> &params);
};

#endif
