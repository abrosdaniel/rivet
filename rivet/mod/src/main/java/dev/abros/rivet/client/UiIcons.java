package dev.abros.rivet.client;
import java.util.Map;
import net.minecraft.client.gui.GuiGraphics;
/** Standard Rivet glyphs on a 12-pixel grid; map artwork delegates to its colour atlas. */
final class UiIcons {
 static final String PLAY="edit_play",PAUSE="edit_pause",PREV="edit_prev",NEXT="edit_next",KEY="edit_key",CUT="edit_cut",MAGNET="edit_magnet",CURVE="edit_curve",UNDO="edit_undo",REDO="edit_redo",FOLDER="edit_folder",LOCK="edit_lock",UNLOCK="edit_unlock";
 static final java.util.List<String> EDIT=java.util.List.of(PLAY,PAUSE,PREV,NEXT,KEY,CUT,MAGNET,CURVE,UNDO,REDO,FOLDER,LOCK,UNLOCK);
 private UiIcons(){}
 static final String BRUSH="brush", EYE="eye", EYE_OFF="eye_off";
 static final String SEARCH="search",REFRESH="refresh",SAVE="save",CHECK="check",DELETE="delete",PLUS="plus",DOWN="down",UP="up",RIGHT="right",CLEAR="clear",PIN="pin",TARGET="target",HOME="home",STAR="star",FLAG="flag",CHEST="chest",DIMENSION="dimension";
 private static final Map<String,int[][]> LINES=Map.ofEntries(
  Map.entry(LOCK,new int[][]{{2,5,10,5},{2,5,2,10},{2,10,10,10},{10,5,10,10},{4,5,4,2},{4,2,8,2},{8,2,8,5},{6,7,6,8}}),
  Map.entry(UNLOCK,new int[][]{{2,5,10,5},{2,5,2,10},{2,10,10,10},{10,5,10,10},{4,5,4,1},{4,1,8,1},{8,1,8,2},{6,7,6,8}}),
  Map.entry(PLAY,new int[][]{{3, 1, 3, 11}, {3, 1, 10, 6}, {10, 6, 3, 11}}),
  Map.entry(PAUSE,new int[][]{{3, 2, 3, 10}, {4, 2, 4, 10}, {8, 2, 8, 10}, {9, 2, 9, 10}}),
  Map.entry(PREV,new int[][]{{1, 2, 1, 10}, {3, 6, 10, 2}, {10, 2, 10, 10}, {10, 10, 3, 6}}),
  Map.entry(NEXT,new int[][]{{10, 2, 10, 10}, {1, 2, 8, 6}, {8, 6, 1, 10}, {1, 10, 1, 2}}),
  Map.entry(KEY,new int[][]{{6, 1, 11, 6}, {11, 6, 6, 11}, {6, 11, 1, 6}, {1, 6, 6, 1}}),
  Map.entry(CUT,new int[][]{{1, 1, 10, 10}, {1, 10, 10, 1}, {1, 1, 1, 3}, {1, 3, 3, 3}, {1, 10, 1, 8}, {1, 8, 3, 8}}),
  Map.entry(MAGNET,new int[][]{{1, 1, 1, 7}, {1, 7, 4, 10}, {4, 10, 7, 10}, {7, 10, 10, 7}, {10, 7, 10, 1}, {3, 1, 3, 7}, {3, 7, 8, 7}, {8, 7, 8, 1}, {1, 3, 3, 3}, {8, 3, 10, 3}}),
  Map.entry(CURVE,new int[][]{{1, 10, 3, 6}, {3, 6, 5, 4}, {5, 4, 10, 2}, {0, 9, 2, 9}, {9, 1, 11, 1}}),
  Map.entry(UNDO,new int[][]{{1, 5, 4, 2}, {1, 5, 4, 8}, {1, 5, 8, 5}, {8, 5, 10, 7}, {10, 7, 10, 10}}),
  Map.entry(REDO,new int[][]{{10, 5, 7, 2}, {10, 5, 7, 8}, {10, 5, 3, 5}, {3, 5, 1, 7}, {1, 7, 1, 10}}),
  Map.entry(FOLDER,new int[][]{{1, 2, 5, 2}, {5, 2, 7, 4}, {7, 4, 11, 4}, {11, 4, 11, 10}, {11, 10, 1, 10}, {1, 10, 1, 2}}),
  Map.entry(BRUSH,new int[][]{{5,5,9,1},{9,1,10,2},{10,2,6,7},{5,5,6,7},{4,6,2,7},{2,7,2,9},{2,9,1,10},{1,10,4,10},{4,10,6,8},{6,8,4,6}}),
  Map.entry(PLUS,new int[][]{{5,2,5,9},{2,5,9,5}}),
  Map.entry(CHECK,new int[][]{{2,6,4,8},{4,8,10,2}}),
  Map.entry(CLEAR,new int[][]{{2,2,9,9},{9,2,2,9}}),
  Map.entry(DOWN,new int[][]{{2,4,5,7},{5,7,8,4}}),
  Map.entry(UP,new int[][]{{2,7,5,4},{5,4,8,7}}),
  Map.entry(RIGHT,new int[][]{{4,2,8,6},{8,6,4,10}}),
  Map.entry(DELETE,new int[][]{{2,3,9,3},{4,1,7,1},{3,4,3,10},{8,4,8,10},{3,10,8,10},{5,5,5,8},{6,5,6,8}}),
  Map.entry(SEARCH,new int[][]{{3,1,6,1},{1,3,1,6},{3,8,6,8},{8,3,8,6},{2,2,2,2},{7,2,7,2},{2,7,2,7},{7,7,10,10}}),
  Map.entry(REFRESH,new int[][]{{3,1,7,1},{7,1,10,4},{10,4,10,7},{10,7,7,10},{7,10,3,10},{3,10,1,8},{1,8,1,5},{8,4,10,4},{10,2,10,4}}),
  Map.entry(SAVE,new int[][]{{1,1,9,1},{9,1,10,2},{10,2,10,10},{10,10,1,10},{1,10,1,1},{3,1,3,4},{3,4,7,4},{7,4,7,1},{3,7,8,7},{3,7,3,10},{8,7,8,10}}),
  Map.entry(PIN,new int[][]{{3,1,8,1},{8,1,10,4},{10,4,6,10},{6,10,1,4},{1,4,3,1},{4,3,7,3},{4,3,4,5},{4,5,7,5},{7,3,7,5}}),
  Map.entry(TARGET,new int[][]{{2,2,9,2},{9,2,9,9},{9,9,2,9},{2,9,2,2},{5,0,5,4},{5,7,5,11},{0,5,4,5},{7,5,11,5}}),
  Map.entry(HOME,new int[][]{{1,5,5,1},{5,1,10,5},{2,5,2,10},{2,10,9,10},{9,10,9,5},{5,7,5,10}}),
  Map.entry(STAR,new int[][]{{5,1,7,4},{7,4,10,4},{10,4,8,6},{8,6,9,10},{9,10,5,8},{5,8,1,10},{1,10,2,6},{2,6,0,4},{0,4,4,4},{4,4,5,1}}),
  Map.entry(FLAG,new int[][]{{2,1,2,10},{2,1,9,1},{9,1,7,4},{7,4,9,6},{9,6,2,6}}),
  Map.entry(CHEST,new int[][]{{1,3,10,3},{10,3,10,10},{10,10,1,10},{1,10,1,3},{1,6,10,6},{5,5,5,8},{6,5,6,8}}),
  Map.entry(DIMENSION,new int[][]{{1,3,5,1},{5,1,10,3},{10,3,5,6},{5,6,1,3},{1,6,5,9},{5,9,10,6}}));
 static void draw(GuiGraphics g,String icon,int x,int y,int color){if(MapGlyphs.supports(icon)){MapGlyphs.draw(g,icon,x-2,y-2,color);return;}if((color>>>24)==0)color|=0xff000000;if(icon.equals(EYE)||icon.equals(EYE_OFF)){line(g,x,y+6,x+3,y+3,color);line(g,x+3,y+3,x+8,y+3,color);line(g,x+8,y+3,x+11,y+6,color);line(g,x+11,y+6,x+8,y+9,color);line(g,x+8,y+9,x+3,y+9,color);line(g,x+3,y+9,x,y+6,color);UiKit.rounded(g,x+4,y+4,4,4,2,color);if(icon.equals(EYE_OFF))line(g,x,y+11,x+11,y,color);return;}if(icon.equals(PLUS)){g.fill(x+5,y+2,x+7,y+10,color);g.fill(x+2,y+5,x+10,y+7,color);return;}if(icon.equals(REFRESH)){line(g,x+3,y+2,x+7,y+2,color);line(g,x+7,y+2,x+9,y+4,color);g.fill(x+7,y+4,x+11,y+6,color);g.fill(x+9,y+2,x+11,y+6,color);line(g,x+9,y+7,x+7,y+9,color);line(g,x+7,y+9,x+3,y+9,color);line(g,x+3,y+9,x+1,y+7,color);line(g,x+1,y+7,x+1,y+4,color);line(g,x+1,y+4,x+3,y+2,color);return;}var lines=LINES.get(icon);if(lines==null)return;for(int[] p:lines)line(g,x+p[0],y+p[1],x+p[2],y+p[3],color);}
 static void line(GuiGraphics g,int x,int y,int endX,int endY,int color){if(UiCanvas.line(g,x,y,endX,endY,color))return;int dx=Math.abs(endX-x),dy=-Math.abs(endY-y),sx=x<endX?1:-1,sy=y<endY?1:-1,error=dx+dy;while(true){g.fill(x,y,x+1,y+1,color);if(x==endX&&y==endY)return;int twice=2*error;if(twice>=dy){error+=dy;x+=sx;}if(twice<=dx){error+=dx;y+=sy;}}}
}
