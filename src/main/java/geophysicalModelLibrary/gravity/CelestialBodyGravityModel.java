package geophysicalModelLibrary.gravity;


import geophysicalModelLibrary.referenceSystems.GeodeticReferenceSystem;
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


	/**
	 * Returns the geodetic reference system whose ellipsoid the geoid undulation is referred to (see {@link #getGeoidUndulation()}).
	 * <p>
	 * An ellipsoidal height combined with the geoid undulation should be measured from the ellipsoid of this reference system.
	 *
	 * @return	geodetic reference system in use.
	 */
	public GeodeticReferenceSystem referenceSystem();

}
