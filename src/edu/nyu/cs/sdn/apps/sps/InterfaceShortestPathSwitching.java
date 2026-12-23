package edu.nyu.cs.sdn.apps.sps;

import net.floodlightcontroller.core.module.IFloodlightService;

/** Brown CS168 starter service contract, retained in the NYU module namespace. */
public interface InterfaceShortestPathSwitching extends IFloodlightService {
    byte getTable();
}
