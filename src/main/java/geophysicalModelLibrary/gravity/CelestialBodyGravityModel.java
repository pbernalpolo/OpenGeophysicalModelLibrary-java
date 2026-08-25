package geophysicalModelLibrary.gravity;


import numericalLibrary.types.Vector3;



/**
 * Represents the gravity model of a celestial body.
 */
public interface CelestialBodyGravityModel
	extends GravityModel
{
    ////////////////////////////////////////////////////////////////
    /// PUBLIC ABSTRACT METHODS
    ////////////////////////////////////////////////////////////////
    
	/**
	 * Returns the geoid undulation  N  in [m] at the position set with {@link #setPosition(Vector3)}:
	 * the height of the geoid above the reference ellipsoid.
	 * It is what relates the ellipsoidal height  h  to the <i>orthometric</i> height (height above mean sea level):
	 * h = H + N .
	 * 
	 * @return	geoid undulation  N  [m].
	 */
	public double getGeoidUndulation();
    
}
