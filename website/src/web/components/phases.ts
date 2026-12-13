/** Plain-language titles and descriptions of the agent's build machine states (doc/build-state-machine.md). */

const PHASES: Record<string, [string, string]> = {
  VALIDATE: ['Checking the task', 'The agent checks the blueprint, the palette and every station before it starts.'],
  'PREPARE.LOCK_CONTROL': ['Taking control', 'The control lock keeps players and other modules from moving the bot during the build.'],
  'PREPARE.GUARD_MODULES': ['Guarding modules', 'Modules that would fight the build (AntiAFK and friends) are paused for the task.'],
  'PREPARE.DUMP_INVENTORY': ['Emptying the inventory', 'The bot stores its own items in the dump chest to free every slot for the build.'],
  'PREPARE.EQUIP': ['Equipping the kit', 'Pickaxe, shovel and axe in the hotbar, food, and room for blocks.'],
  'PREPARE.SURVEY': ['Reading the chests', 'The bot opens every restock chest to see which blocks it holds for each color.'],
  'PREPARE.FETCH_MAP': ['Fetching a map', 'An empty map comes from its restock chest.'],
  'PREPARE.PLAN': ['Planning trips', 'The planner cuts the map into bands and loads so each trip carries what it needs.'],
  'PREPARE.CREATE_MAP': ['Creating the map', 'The empty map is used over the cell so it is bound to exactly this 128 × 128 area.'],
  'BUILD.NEXT_TRIP': ['Next trip', 'The next band of rows is chosen.'],
  'BUILD.SERVICE_STOP': ['Service stop', 'Food, tool durability and the xp bath are topped up between loads.'],
  'BUILD.RESTOCK': ['Restocking blocks', 'The bot takes the blocks for this load from the restock chests in the yard.'],
  'BUILD.TO_BAND': ['Walking to the band', 'The bot walks north to the band: the arc of pixels this trip will finalize.'],
  'BUILD.EDIT': ['Editing the band', 'Each column of the band gets its color at the planned height, west to east.'],
  'BUILD.COLLECT': ['Collecting drops', 'Every item dropped in the trip area is picked up before it despawns.'],
  'BUILD.AUDIT': ['Checking the band', 'The edited columns are read back; anything wrong is fixed on the spot.'],
  'BUILD.TO_LANE': ['Walking to the lane', 'The map only updates rows about 120 blocks north of the holder, so the bot walks south to the lane.'],
  'BUILD.HOLD': ['Holding the map', 'The map is held row by row; pixels on the edge of the update disc get their final color.'],
  'BUILD.VERIFY': ['Verifying rows', 'The finished rows are compared with the blueprint.'],
  FINAL_VERIFY: ['Final check', 'Every pixel of the map is compared with the blueprint.'],
  LOCK_MAP: ['Locking the map', 'The cartography table locks the map so it never changes again.'],
  RENAME: ['Naming the map', 'The locked map gets the task\'s name at the anvil, with a level from the xp bath if needed.'],
  DELIVER: ['Delivering', 'The locked map goes into the product chest.'],
  CLEANUP: ['Cleaning up', 'The cell is cleared for the next build.'],
  RESTORE: ['Restoring', 'The bot takes back its own items and gives control back.'],
  HANDOVER: ['Handing over', 'The account is being swapped: the map and the blocks go back to the station chests, the bot takes its own items back, and the next account carries the task on.'],
  PAUSED: ['Paused', 'The task waits: for supplies, for control, or for a player to leave.'],
  DONE: ['Done', 'The map is finished and delivered.'],
  FAILED: ['Failed', 'The task stopped with an error.'],
  CANCELLED: ['Cancelled', 'The task was cancelled.'],
};

export function phaseOf(state: string | null | undefined): [string, string] {
  if (!state) return ['Idle', 'No task. The agent waits for the dispatcher.'];
  return PHASES[state] ?? [state, ''];
}

export const TERMINAL = new Set(['DONE', 'FAILED', 'CANCELLED']);
