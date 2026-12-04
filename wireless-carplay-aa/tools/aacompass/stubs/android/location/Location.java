package android.location;

public class Location {
    private boolean hasSpeed;
    private float speed;
    private boolean hasBearing;
    private float bearing;

    public Location(String provider) {}

    public Location(Location other) {
        if (other != null) {
            this.hasSpeed = other.hasSpeed;
            this.speed = other.speed;
            this.hasBearing = other.hasBearing;
            this.bearing = other.bearing;
        }
    }

    public boolean hasSpeed() {
        return hasSpeed;
    }

    public float getSpeed() {
        return speed;
    }

    public void setSpeed(float s) {
        this.speed = s;
        this.hasSpeed = true;
    }

    public void removeSpeed() {
        this.speed = 0f;
        this.hasSpeed = false;
    }

    public boolean hasBearing() {
        return hasBearing;
    }

    public float getBearing() {
        return bearing;
    }

    public void setBearing(float b) {
        this.bearing = b;
        this.hasBearing = true;
    }

    public void removeBearing() {
        this.bearing = 0f;
        this.hasBearing = false;
    }
}
