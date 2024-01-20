package makamys.neodymium;


public class Constants {
    
    public static final String MODID = "neodymium";
    public static final String VERSION = "0.3.1";
    public static final System.Logger LOGGER = System.getLogger(MODID);
    
    public static final String PROTOCOL = "neodymiumvirtualjar";
    
    public static final boolean KEEP_RENDER_LIST_LOGIC = Boolean.parseBoolean(System.getProperty("neodymium.keepRenderListLogic", "false"));
    
}
