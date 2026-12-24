# Railway Volume Setup Guide

This guide explains how to configure persistent storage for your trading application on Railway using volumes.

## Overview

The application now uses a Railway volume mounted at `/data` to persist all accumulating data across deployments. This includes:
- Trading history (`daily-trading-sim.json`, `real-trading.json`)
- Agent state (`agent-state.json`, `agent-history.json`)
- Buy recommendations (`buy-recommendations.json`)
- User data (`users.json`)
- Cache files (`finder-cache/`, `institutional-flow-cache/`, etc.)

## Railway Configuration Steps

### 1. Create a Volume

1. Go to your Railway project
2. Navigate to your service
3. Click on the "Volumes" tab
4. Click "Create Volume"
5. Name it: `data-volume` (or any name you prefer)
6. Select the volume size (recommended: 1GB minimum, 5GB for extensive use)
7. Click "Create"

### 2. Mount the Volume

1. In your service settings, go to the "Volumes" section
2. Click "Add Volume Mount"
3. Configure the mount:
   - **Volume**: Select the volume you created (`data-volume`)
   - **Mount Path**: `/data`
4. Click "Add"

### 3. Set Environment Variable

1. Go to the "Variables" tab in your service settings
2. Add a new environment variable:
   - **Key**: `DATA_DIR`
   - **Value**: `/data`
3. Click "Add Variable"

### 4. Redeploy

After making these changes, Railway will automatically redeploy your service with the volume mounted.

## How It Works

### First Deployment
- The entrypoint script (`entrypoint.sh`) runs on container startup
- It copies seed files from `/app/seed-data` to `/data` only if they don't exist
- This initializes the volume with default configuration files

### Subsequent Deployments
- The Railway volume persists across deployments
- Existing files in `/data` are NOT overwritten
- Only new files from the image are copied if they don't already exist
- Your accumulated data (trades, recommendations, cache) remains intact

## Files That Persist

The following files/directories are persisted in the `/data` volume:

### Trading Data
- `daily-trading-sim.json` - Simulation trading history
- `real-trading.json` - Real trading history (if using Alpaca)

### Agent Data
- `agent-state.json` - Agent system state
- `agent-history.json` - Agent execution history
- `buy-recommendations.json` - Accumulated buy signals
- `rejected-signals.json` - Rejected signal tracking
- `success-recipes.json` - Success recipe analytics
- `users.json` - User management data

### Cache Directories
- `finder-cache/` - Daily finder results and position tracking
- `institutional-flow-cache/` - Institutional flow data
- `weekly-cache/` - Weekly analysis cache
- `analysts-cache/` - Analyst ratings cache
- `alpha-agent/` - Alpha agent cache
- `monitoring-cache/` - Monitoring data cache
- `monitoring-data/` - Monitoring data storage

## Local Development

For local development, the application defaults to using the current directory (`.`) for data files. To test with the volume setup locally:

```bash
export DATA_DIR=./data
java -jar target/trading-model*.jar
```

Or use Docker with a volume mount:

```bash
docker run -v $(pwd)/data:/data -e DATA_DIR=/data -p 8100:8100 your-image-name
```

## Troubleshooting

### Volume Not Mounting
- Check Railway service logs for mount errors
- Verify the volume is created and attached to the service
- Ensure the mount path is exactly `/data`

### Data Lost After Deployment
- Verify the volume is mounted at `/data` (not `/app/data`)
- Check that `DATA_DIR` environment variable is set to `/data`
- Review Railway volume status in the dashboard

### Permission Errors
- The entrypoint script creates directories with default permissions
- If you encounter permission issues, the script may need adjustment for your specific Railway environment

## Migration from Old Setup

If you have existing data in the old structure:

1. Before deploying, backup your existing data
2. Deploy with the new volume setup
3. The first deployment will seed with default files
4. Manually copy any important historical data to the volume via Railway's shell or by temporarily mounting the volume locally

## Cost Considerations

Railway volumes are billed based on storage size:
- 1GB volume: ~$0.25/month (varies by Railway pricing)
- Monitor your usage in the Railway dashboard
- Clean up old cache files periodically if needed (use `/api/clear-cache` endpoint)
